package vn.edu.uet.cinema.business.account;

public class InvalidVerificationTokenException extends RuntimeException {

    public InvalidVerificationTokenException() {
        super("Invalid or expired verification token");
    }
}
