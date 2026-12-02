package dk.greenhour.market;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import dk.greenhour.market.EnergiDataServiceClient.Co2Record;
import dk.greenhour.market.MarketDataImporter.SlotKey;
import org.junit.jupiter.api.Test;

class MarketDataImporterTest {

    @Test
    void averagesFiveMinuteCo2IntoQuarterHourSlots() {
        var records = List.of(
            co2("DK1", "2026-11-18T12:00:00", "100"),
            co2("DK1", "2026-11-18T12:05:00", "110"),
            co2("DK1", "2026-11-18T12:10:00", "120"),
            co2("DK1", "2026-11-18T12:15:00", "200"));

        var averages = MarketDataImporter.averagePerSlot(records);

        assertThat(averages).hasSize(2);
        assertThat(averages.get(key("DK1", "2026-11-18T12:00:00Z"))).isEqualByComparingTo("110");
        assertThat(averages.get(key("DK1", "2026-11-18T12:15:00Z"))).isEqualByComparingTo("200");
    }

    @Test
    void keepsAreasApart() {
        var averages = MarketDataImporter.averagePerSlot(List.of(
            co2("DK1", "2026-11-18T12:00:00", "100"),
            co2("DK2", "2026-11-18T12:00:00", "300")));

        assertThat(averages.get(key("DK1", "2026-11-18T12:00:00Z"))).isEqualByComparingTo("100");
        assertThat(averages.get(key("DK2", "2026-11-18T12:00:00Z"))).isEqualByComparingTo("300");
    }

    @Test
    void skipsRecordsWithoutAValue() {
        var averages = MarketDataImporter.averagePerSlot(List.of(
            co2("DK1", "2026-11-18T12:00:00", null),
            co2("DK1", "2026-11-18T12:05:00", "90")));

        assertThat(averages.get(key("DK1", "2026-11-18T12:00:00Z"))).isEqualByComparingTo("90");
    }

    @Test
    void averagesFiveMinuteCo2IntoWholeHours() {
        var records = new ArrayList<Co2Record>();
        for (int minute = 0; minute < 60; minute += 5) {
            records.add(co2("DK2", "2024-03-05T10:%02d:00".formatted(minute), String.valueOf(100 + minute)));
        }
        records.add(co2("DK2", "2024-03-05T11:00:00", "500"));

        var averages = MarketDataImporter.averagePerSlot(records, Duration.ofHours(1));

        // 100, 105, ... 155 -> mean 127.5
        assertThat(averages.get(key("DK2", "2024-03-05T10:00:00Z"))).isEqualByComparingTo("127.5");
        assertThat(averages.get(key("DK2", "2024-03-05T11:00:00Z"))).isEqualByComparingTo("500");
    }

    @Test
    void quarterHourEraStartsAtDanishMidnightOnFirstOctober2025() {
        assertThat(MarketDataImporter.QUARTER_HOUR_ERA_START)
            .isEqualTo(Instant.parse("2025-09-30T22:00:00Z"));
    }

    private static SlotKey key(String area, String instant) {
        return new SlotKey(area, Instant.parse(instant));
    }

    private static Co2Record co2(String area, String utc, String value) {
        return new Co2Record(LocalDateTime.parse(utc), area, value == null ? null : new BigDecimal(value));
    }
}
