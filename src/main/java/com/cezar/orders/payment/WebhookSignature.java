package com.cezar.orders.payment;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Proves that a webhook came from the gateway: {@code t=<unix seconds>,v1=<hex HMAC-SHA256 of "t.body">}.
 * The timestamp is signed too, so a captured request cannot be replayed later.
 */
@Component
public class WebhookSignature {

    private static final Pattern FORMAT = Pattern.compile("t=(\\d{1,12}),v1=([0-9a-f]{64})");

    private final PaymentProperties properties;
    private final Clock clock;

    WebhookSignature(PaymentProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    boolean isValid(String header, byte[] body) {
        Matcher parts = FORMAT.matcher(header == null ? "" : header);
        if (!parts.matches()) {
            return false;
        }
        long timestamp = Long.parseLong(parts.group(1));
        long age = Math.abs(clock.instant().getEpochSecond() - timestamp);
        byte[] given = HexFormat.of().parseHex(parts.group(2));
        // MessageDigest.isEqual is constant-time: how long it takes says nothing about the right signature
        return age <= properties.tolerance().toSeconds() && MessageDigest.isEqual(given, hmac(timestamp, body));
    }

    public String sign(byte[] body) {
        long timestamp = clock.instant().getEpochSecond();
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(hmac(timestamp, body));
    }

    private byte[] hmac(long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.webhookSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every JVM ships HmacSHA256", e);
        }
    }
}
