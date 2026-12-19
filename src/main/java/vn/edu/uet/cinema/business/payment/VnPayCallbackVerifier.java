package vn.edu.uet.cinema.business.payment;

import java.util.Map;

public interface VnPayCallbackVerifier {

    boolean verifySignature(Map<String, String> params);
}
