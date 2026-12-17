package vn.edu.uet.cinema.persistence.account;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Repository;
import vn.edu.uet.cinema.business.PageResult;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.AccountRepository;
import vn.edu.uet.cinema.business.account.EmailTakenException;
import vn.edu.uet.cinema.business.account.Role;

@Repository
class JpaAccountRepository implements AccountRepository {

private final AccountEntityRepository jpa;

JpaAccountRepository(AccountEntityRepository jpa) {
this.jpa = jpa;
}

@Override
public Optional<Account> findById(UUID id) {
return jpa.findById(id).map(AccountEntity::toAccount);
}

@Override
public Optional<Account> findByEmail(String email) {
return jpa.findByEmail(email).map(AccountEntity::toAccount);
}

@Override
public boolean existsByEmail(String email) {
return jpa.existsByEmail(email);
}

@Override
public boolean existsByRole(Role role) {
return jpa.existsByRole(role);
}

@Override
public PageResult<Account> findByRole(Role role, int page, int size) {
int p = PageResult.normalizePage(page);
int s = PageResult.normalizeSize(size);
PageRequest pageable = PageRequest.of(p - 1, s, Sort.by("email", "id").ascending());
Page<AccountEntity> result = jpa.findByRole(role, pageable);
List<Account> items = result.getContent().stream().map(AccountEntity::toAccount).toList();
return PageResult.of(items, p, s, result.getTotalElements());
}

@Override
public Account save(Account account) {
try {
return jpa.saveAndFlush(AccountEntity.from(account)).toAccount();
} catch (DataIntegrityViolationException e) {
// Two registrations with the same email raced past existsByEmail; the unique constraint decides.
throw new EmailTakenException();
}
}

@Override
public Optional<Account> findByVerificationTokenHash(String tokenHash) {
return jpa.findByVerificationTokenHash(tokenHash).map(AccountEntity::toAccount);
}
}