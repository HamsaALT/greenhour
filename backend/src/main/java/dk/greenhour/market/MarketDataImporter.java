package dk.greenhour.market;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import dk.greenhour.market.EnergiDataServiceClient.Co2Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class MarketDataImporter {

    private static final Logger log = LoggerFactory.getLogger(MarketDataImporter.class);
    private static final Duration QUARTER_HOUR = Duration.ofMinutes(15);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final BigDecimal KWH_PER_MWH = BigDecimal.valueOf(1000);

    /**
     * The first quarter-hour market slot: 1 October 2025 00:00 Danish time. Prices before it
     * are hourly and come from Elspotprices, prices from it on come from DayAheadPrices.
     */
    public static final Instant QUARTER_HOUR_ERA_START = MarketCalendar.startOfDay(LocalDate.of(2025, 10, 1));

    // Real prices replace demo data for the whole Danish day first (see deleteDemoDays), so
    // the conflicting row here is always a real one. Measured CO2 wins over a forecast, and a
    // null in the incoming row means "no CO2 figure yet", which must not wipe out one we have.
    private static final String UPSERT = """
        insert into market_interval (price_area, interval_start, price_dkk_per_kwh, co2_g_per_kwh,
                                     co2_is_forecast, resolution_minutes, source, updated_at)
        values (?, ?, ?, ?, ?, ?, 'ENERGINET', now())
        on conflict (price_area, interval_start) do update set
            price_dkk_per_kwh = excluded.price_dkk_per_kwh,
            co2_g_per_kwh = coalesce(excluded.co2_g_per_kwh, market_interval.co2_g_per_kwh),
            co2_is_forecast = case when excluded.co2_g_per_kwh is null
                                   then market_interval.co2_is_forecast
                                   else excluded.co2_is_forecast end,
            resolution_minutes = excluded.resolution_minutes,
            source = 'ENERGINET',
            updated_at = now()
        """;

    private static final String DELETE_DEMO_DAY = """
        delete from market_interval
        where source = 'DEMO' and price_area = ? and interval_start >= ? and interval_start < ?
        """;

    private final EnergiDataServiceClient client;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final AtomicReference<ImportStatus> lastStatus = new AtomicReference<>();

    public MarketDataImporter(EnergiDataServiceClient client, JdbcTemplate jdbc,
                              PlatformTransactionManager transactionManager, Clock clock) {
        this.client = client;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * Fetches first, then writes everything in one short transaction. The HTTP calls
     * can take a while (retries on rate limiting), and shouldn't hold a DB connection.
     */
    public ImportResult importRange(Instant from, Instant to) {
        try {
            List<PricePoint> prices = fetchPrices(from, to);
            List<Co2Record> measured = client.fetchCo2(from, to);
            List<Co2Record> forecast = mayHaveForecast(to) ? client.fetchCo2Forecast(from, to) : List.of();
            List<Object[]> rows = buildRows(prices, new Co2Averages(measured), new Co2Averages(forecast));

            transaction.executeWithoutResult(status -> {
                deleteDemoDays(prices);
                jdbc.batchUpdate(UPSERT, rows);
            });

            int withCo2 = (int) rows.stream().filter(r -> r[3] != null).count();
            var result = new ImportResult(from, to, rows.size(), withCo2);
            lastStatus.set(new ImportStatus(clock.instant(), result, null));
            log.info("Imported {} market slots ({} with CO2) for {} to {}", rows.size(), withCo2, from, to);
            return result;
        } catch (MarketDataUnavailableException e) {
            lastStatus.set(new ImportStatus(clock.instant(), null, e.getMessage()));
            throw e;
        }
    }

    public Optional<ImportStatus> lastStatus() {
        return Optional.ofNullable(lastStatus.get());
    }

    /** Splits the range at the switch to quarter hours and asks each data set only for its own part. */
    private List<PricePoint> fetchPrices(Instant from, Instant to) {
        List<PricePoint> prices = new ArrayList<>();
        if (from.isBefore(QUARTER_HOUR_ERA_START)) {
            Instant end = to.isBefore(QUARTER_HOUR_ERA_START) ? to : QUARTER_HOUR_ERA_START;
            for (var p : client.fetchHourlyPrices(from, end)) {
                prices.add(new PricePoint(p.priceArea(), p.start(), p.priceDkkPerMwh(), HOUR));
            }
        }
        if (to.isAfter(QUARTER_HOUR_ERA_START)) {
            Instant start = from.isAfter(QUARTER_HOUR_ERA_START) ? from : QUARTER_HOUR_ERA_START;
            for (var p : client.fetchPrices(start, to)) {
                prices.add(new PricePoint(p.priceArea(), p.start(), p.priceDkkPerMwh(), QUARTER_HOUR));
            }
        }
        return prices.stream()
            .filter(p -> p.dkkPerMwh() != null && isKnownArea(p.area()))
            .toList();
    }

    /**
     * Energinet only forecasts CO2 for the current day. For older ranges the call would cost a
     * request against the rate limit and return nothing we'd use, since measured values win.
     */
    private boolean mayHaveForecast(Instant to) {
        LocalDate today = LocalDate.now(clock.withZone(MarketCalendar.ZONE));
        return to.isAfter(MarketCalendar.startOfDay(today.minusDays(1)));
    }

    /** Removes every demo row on the Danish days we got real prices for, so no day mixes the two. */
    private void deleteDemoDays(List<PricePoint> prices) {
        List<Object[]> days = prices.stream()
            .map(p -> new AreaDay(p.area(), LocalDate.ofInstant(p.start(), MarketCalendar.ZONE)))
            .distinct()
            .map(d -> new Object[] {
                d.area(),
                Timestamp.from(MarketCalendar.startOfDay(d.day())),
                Timestamp.from(MarketCalendar.endOfDay(d.day()))
            })
            .toList();
        jdbc.batchUpdate(DELETE_DEMO_DAY, days);
    }

    private static List<Object[]> buildRows(List<PricePoint> prices, Co2Averages measured, Co2Averages forecast) {
        List<Object[]> rows = new ArrayList<>();
        for (var price : prices) {
            var key = new SlotKey(price.area(), price.start());
            BigDecimal co2 = measured.per(price.duration()).get(key);
            boolean isForecast = false;
            if (co2 == null) {
                co2 = forecast.per(price.duration()).get(key);
                isForecast = co2 != null;
            }
            rows.add(new Object[] {
                price.area(),
                Timestamp.from(price.start()),
                price.dkkPerMwh().divide(KWH_PER_MWH, 5, RoundingMode.HALF_UP),
                co2,
                isForecast,
                (int) price.duration().toMinutes()
            });
        }
        return rows;
    }

    private static boolean isKnownArea(String area) {
        return "DK1".equals(area) || "DK2".equals(area);
    }

    /** CO2 comes in 5-minute steps, prices in 15-minute steps. Average the CO2 into price slots. */
    static Map<SlotKey, BigDecimal> averagePerSlot(Collection<Co2Record> records) {
        return averagePerSlot(records, QUARTER_HOUR);
    }

    /**
     * Averages 5-minute CO2 values into slots of the given length, aligned to UTC. Danish time is
     * a whole number of hours from UTC, so UTC hours and quarters are Danish ones too.
     */
    static Map<SlotKey, BigDecimal> averagePerSlot(Collection<Co2Record> records, Duration slot) {
        long slotSeconds = slot.toSeconds();
        Map<SlotKey, List<BigDecimal>> bySlot = records.stream()
            .filter(r -> r.gramsPerKwh() != null)
            .collect(Collectors.groupingBy(
                r -> new SlotKey(r.priceArea(),
                    Instant.ofEpochSecond(Math.floorDiv(r.start().getEpochSecond(), slotSeconds) * slotSeconds)),
                Collectors.mapping(Co2Record::gramsPerKwh, Collectors.toList())));

        Map<SlotKey, BigDecimal> averages = new HashMap<>();
        bySlot.forEach((key, values) -> averages.put(key,
            values.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(values.size()), 2, RoundingMode.HALF_UP)));
        return averages;
    }

    /** CO2 averages per slot length, computed once per import and only for the lengths needed. */
    private static final class Co2Averages {
        private final Collection<Co2Record> records;
        private final Map<Duration, Map<SlotKey, BigDecimal>> bySlotLength = new HashMap<>();

        Co2Averages(Collection<Co2Record> records) {
            this.records = records;
        }

        Map<SlotKey, BigDecimal> per(Duration slot) {
            return bySlotLength.computeIfAbsent(slot, s -> averagePerSlot(records, s));
        }
    }

    private record PricePoint(String area, Instant start, BigDecimal dkkPerMwh, Duration duration) {
    }

    private record AreaDay(String area, LocalDate day) {
    }

    record SlotKey(String area, Instant start) {
    }

    public record ImportResult(Instant from, Instant to, int slotsStored, int slotsWithCo2) {
    }

    public record ImportStatus(Instant ranAt, ImportResult result, String error) {
    }
}
