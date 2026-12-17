package vn.edu.uet.cinema.business.account;

import java.util.Optional;
import java.util.UUID;
import vn.edu.uet.cinema.business.PageResult;

public interface AccountRepository {

Optional<Account> findById(UUID id);

Optional<Account> findByEmail(String email);

boolean existsByEmail(String email);

boolean existsByRole(Role role);

PageResult<Account> findByRole(Role role, int page, int size);

/** @throws EmailTakenException if the email is already taken */
Account save(Account account);

Optional<Account> findByVerificationTokenHash(String tokenHash);
}