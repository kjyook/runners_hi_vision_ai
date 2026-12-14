package com.runnershigh.service.shared;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
public final class ServiceTime {
    private static final DateTimeFormatter FORMAT = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private ServiceTime() {}
    public static String format(Instant instant) { return FORMAT.format(instant); }
}
