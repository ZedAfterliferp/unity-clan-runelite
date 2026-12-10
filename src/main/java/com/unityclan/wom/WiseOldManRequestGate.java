package com.unityclan.wom;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * Coordinates all Wise Old Man requests made by the plugin.
 *
 * Requests are serialized and spaced apart so separate panels cannot
 * accidentally create a burst of API traffic. A 429 response activates
 * a shared cooldown for every WOM-backed panel.
 */
public final class WiseOldManRequestGate
{
    private static final Object LOCK = new Object();
    private static final long SPACING_MS = TimeUnit.SECONDS.toMillis(10);
    private static final long DEFAULT_429_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long MAX_429_MS = TimeUnit.HOURS.toMillis(1);

    private static long nextAllowedAt;
    private static long cooldownUntil;
    private static int consecutive429;

    private WiseOldManRequestGate()
    {
    }

    public static <T> T execute(Callable<T> request) throws Exception
    {
        synchronized (LOCK)
        {
            long now = System.currentTimeMillis();
            long cooldown = cooldownUntil - now;
            if (cooldown > 0)
            {
                throw cooldownException(cooldown);
            }

            long remaining;
            while ((remaining = nextAllowedAt - System.currentTimeMillis()) > 0)
            {
                LOCK.wait(remaining);
                cooldown = cooldownUntil - System.currentTimeMillis();
                if (cooldown > 0)
                {
                    throw cooldownException(cooldown);
                }
            }

            // Reserve a gap even if the request fails unexpectedly.
            nextAllowedAt = System.currentTimeMillis() + SPACING_MS;
            try
            {
                T result = request.call();
                consecutive429 = 0;
                nextAllowedAt = Math.max(nextAllowedAt,
                        System.currentTimeMillis() + SPACING_MS);
                return result;
            }
            catch (Exception ex)
            {
                // HTTP clients normally call onRateLimited when they see 429.
                // Keep this fallback for callers that only surface "HTTP 429".
                if (is429(ex) && cooldownUntil <= System.currentTimeMillis())
                {
                    applyRateLimit(0L);
                }
                throw ex;
            }
        }
    }

    /**
     * Call immediately when an HTTP 429 is observed. Retry-After may be
     * either delta-seconds or an RFC 1123 HTTP date. If it is missing or
     * invalid, use an exponential fallback cooldown.
     */
    public static void onRateLimited(String retryAfter)
    {
        synchronized (LOCK)
        {
            applyRateLimit(parseRetryAfter(retryAfter));
            LOCK.notifyAll();
        }
    }

    private static void applyRateLimit(long retryAfterMs)
    {
        consecutive429 = Math.min(consecutive429 + 1, 6);
        long exponential = DEFAULT_429_MS * (1L << (consecutive429 - 1));
        long delay = Math.max(retryAfterMs, Math.min(MAX_429_MS, exponential));
        cooldownUntil = Math.max(cooldownUntil,
                System.currentTimeMillis() + delay);
        nextAllowedAt = Math.max(nextAllowedAt, cooldownUntil);
    }

    private static long parseRetryAfter(String value)
    {
        if (value == null || value.trim().isEmpty())
        {
            return 0L;
        }

        String retryAfter = value.trim();
        try
        {
            return Math.max(0L, TimeUnit.SECONDS.toMillis(
                    Long.parseLong(retryAfter)));
        }
        catch (NumberFormatException ignored)
        {
            try
            {
                Instant retryAt = ZonedDateTime.parse(
                        retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant();
                return Math.max(0L,
                        Duration.between(Instant.now(), retryAt).toMillis());
            }
            catch (RuntimeException invalidDate)
            {
                return 0L;
            }
        }
    }

    private static IllegalStateException cooldownException(long remainingMs)
    {
        long minutes = Math.max(1L, (remainingMs + 59999L) / 60000L);
        return new IllegalStateException(
                "WOM cooldown active (" + minutes + "m)");
    }

    private static boolean is429(Exception ex)
    {
        String message = ex.getMessage();
        return message != null && message.contains("429");
    }
}
