package vn.edu.uet.cinema.persistence.account;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.Role;

@Entity
@Table(name = "account")
class AccountEntity {

	@Id
	private UUID id;
	private String email;
	private String passwordHash;
	private String fullName;
	@Enumerated(EnumType.STRING)
	private Role role;
	private boolean emailVerified;
	private String verificationTokenHash;
	private Instant verificationTokenExpiresAt;


	protected AccountEntity() {
	}

	static AccountEntity from(Account account) {
		AccountEntity entity = new AccountEntity();
		entity.id = account.id();
		entity.email = account.email();
		entity.passwordHash = account.passwordHash();
		entity.fullName = account.fullName();
		entity.role = account.role();
		entity.emailVerified = account.emailVerified();
		entity.verificationTokenHash = account.verificationTokenHash();
		entity.verificationTokenExpiresAt = account.verificationTokenExpiresAt();
		return entity;
	}

	Account toAccount() {
		return new Account(id, email, passwordHash, fullName, role, emailVerified, verificationTokenHash, verificationTokenExpiresAt);
	}
}
