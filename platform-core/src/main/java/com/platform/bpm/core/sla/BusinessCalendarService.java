package com.platform.bpm.core.sla;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Set;

/**
 * Computes SLA deadlines using business working hours (skipping weekends and configured holidays).
 */
@Service
public class BusinessCalendarService {

    private final ZoneId zoneId;
    private final LocalTime workStart;
    private final LocalTime workEnd;
    private final Set<LocalDate> holidays;

    public BusinessCalendarService(
            @Value("${platform.sla.timezone:Asia/Ho_Chi_Minh}") String timezone,
            @Value("${platform.sla.work-start:08:30}") String workStart,
            @Value("${platform.sla.work-end:17:30}") String workEnd) {
        this.zoneId = ZoneId.of(timezone);
        this.workStart = LocalTime.parse(workStart);
        this.workEnd = LocalTime.parse(workEnd);
        this.holidays = Set.of();
    }

    public Instant addBusinessDuration(Instant startInstant, Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            return startInstant;
        }
        ZonedDateTime cursor = alignToBusinessHours(startInstant.atZone(zoneId));
        long remainingMinutes = duration.toMinutes();

        while (remainingMinutes > 0) {
            ZonedDateTime endOfDay = cursor.with(workEnd);
            long availableToday = Duration.between(cursor, endOfDay).toMinutes();
            if (remainingMinutes <= availableToday) {
                cursor = cursor.plusMinutes(remainingMinutes);
                remainingMinutes = 0;
            } else {
                remainingMinutes -= availableToday;
                cursor = nextWorkingDayStart(cursor.toLocalDate().plusDays(1));
            }
        }
        return cursor.toInstant();
    }

    private ZonedDateTime alignToBusinessHours(ZonedDateTime dt) {
        if (!isWorkingDay(dt.toLocalDate())) {
            return nextWorkingDayStart(dt.toLocalDate().plusDays(1));
        }
        if (dt.toLocalTime().isBefore(workStart)) {
            return dt.with(workStart);
        }
        if (!dt.toLocalTime().isBefore(workEnd)) {
            return nextWorkingDayStart(dt.toLocalDate().plusDays(1));
        }
        return dt;
    }

    private ZonedDateTime nextWorkingDayStart(LocalDate date) {
        LocalDate d = date;
        while (!isWorkingDay(d)) {
            d = d.plusDays(1);
        }
        return ZonedDateTime.of(d, workStart, zoneId);
    }

    private boolean isWorkingDay(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        return dow != DayOfWeek.SATURDAY
                && dow != DayOfWeek.SUNDAY
                && !holidays.contains(date);
    }
}
