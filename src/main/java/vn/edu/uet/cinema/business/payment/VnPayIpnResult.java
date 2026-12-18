package vn.edu.uet.cinema.business.payment;

public record VnPayIpnResult(
        String rspCode,
        String message) {
}
