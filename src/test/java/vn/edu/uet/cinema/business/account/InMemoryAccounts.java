package vn.edu.uet.cinema.business.account;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import vn.edu.uet.cinema.business.PageResult;

/** In-memory {@link AccountRepository} for business tests. */
public class InMemoryAccounts implements AccountRepository {

private final Map<UUID, Account> rows = new HashMap<>();

public int size() {
return rows.size();
}

@Override
public Optional<Account> findById(UUID id) {
return Optional.ofNullable(rows.get(id));
}

@Override
public Optional<Account> findByEmail(String email) {
return rows.values().stream().filter(a -> a.email().equals(email)).findFirst();
}

@Override
public boolean existsByEmail(String email) {
return findByEmail(email).isPresent();
}

@Override
public boolean existsByRole(Role role) {
return rows.values().stream().anyMatch(a -> a.role() == role);
}

@Override
public PageResult<Account> findByRole(Role role, int page, int size) {
int p = PageResult.normalizePage(page);
int s = PageResult.normalizeSize(size);
List<Account> matching = rows.values().stream()
.filter(a -> a.role() == role)
.sorted(Comparator.comparing(Account::email).thenComparing(Account::id))
.toList();
int from = Math.min((p - 1) * s, matching.size());
int to = Math.min(from + s, matching.size());
return PageResult.of(matching.subList(from, to), p, s, matching.size());
}

@Override
public Account save(Account account) {
rows.put(account.id(), account);
return account;
}

@Override
public Optional<Account> findByVerificationTokenHash(String tokenHash) {
return rows.values().stream().filter(a -> Objects.equals(a.verificationTokenHash(), tokenHash)).findFirst();
}
}