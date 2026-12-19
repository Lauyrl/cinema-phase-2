package vn.edu.uet.cinema.config.payment;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import vn.edu.uet.cinema.business.payment.VnPayCallbackVerifier;

public class VnPaySigner implements VnPayCallbackVerifier {

    private final PaymentProperties.VnPayProperties vnPayProperties;

    public VnPaySigner(PaymentProperties.VnPayProperties vnPayProperties) {
        this.vnPayProperties = vnPayProperties;
    }

    public String buildPaymentUrl(String baseUrl, Map<String, String> params, String hashSecret) {
        String encodedQuery = buildEncodedData(params);
        String secureHash = hmacSha512(hashSecret, encodedQuery);
        return baseUrl + "?" + encodedQuery + "&vnp_SecureHash=" + secureHash;
    }

    public String signParams(Map<String, String> params) {
        return hmacSha512(vnPayProperties.getHashSecret(), buildEncodedData(params));
    }

    @Override
    public boolean verifySignature(Map<String, String> params) {
        String hashSecret = vnPayProperties.getHashSecret();
        if (hashSecret == null || hashSecret.isBlank() || params == null) {
            return false;
        }
        String receivedHash = params.get("vnp_SecureHash");
        if (receivedHash == null || receivedHash.isBlank()) {
            return false;
        }
        String expectedHash = hmacSha512(hashSecret, buildEncodedData(params));
        return MessageDigest.isEqual(
                expectedHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                receivedHash.strip().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    public static String hmacSha512(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA512", e);
        }
    }

    private static String buildEncodedData(Map<String, String> params) {
        TreeMap<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null || value.isEmpty()) {
                continue;
            }
            if ("vnp_SecureHash".equals(key) || "vnp_SecureHashType".equals(key)) {
                continue;
            }
            sorted.put(key, value);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }
}
