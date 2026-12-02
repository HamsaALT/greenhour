-- Until 30 September 2025 the Danish day-ahead market traded whole hours
-- (Energinet's Elspotprices data set). From 1 October 2025 it trades quarter
-- hours (DayAheadPrices). An hourly price is stored as one 60-minute row, so it
-- is never shown as four separate quarter-hour prices.
alter table market_interval
    add column resolution_minutes integer not null default 15,
    add constraint market_interval_resolution_chk check (resolution_minutes in (15, 60));
