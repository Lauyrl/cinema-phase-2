package vn.edu.uet.cinema.persistence.auditorium;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.Seat;
import vn.edu.uet.cinema.business.auditorium.SeatType;

class JpaAuditoriumRepositoryTest {

	@Test
	void cacheHitSkipsReadOnlyTransactionAndRepositoryAndDeleteInvalidatesCache() {
		AuditoriumEntityRepository jpa = mock(AuditoriumEntityRepository.class);
		CountingTransactionOperations txOps = new CountingTransactionOperations();
		JpaAuditoriumRepository repository = new JpaAuditoriumRepository(jpa, txOps);

		UUID auditoriumId = UUID.randomUUID();
		Auditorium auditorium = new Auditorium(
			auditoriumId,
			UUID.randomUUID(),
			"Main Hall",
			1,
			2,
			List.of(
				new Seat(UUID.randomUUID(), "A", 1, SeatType.STANDARD),
				new Seat(UUID.randomUUID(), "A", 2, SeatType.STANDARD)));
		when(jpa.findById(auditoriumId)).thenReturn(Optional.of(AuditoriumEntity.from(auditorium)));

		// 1st lookup: cache miss hits transaction + JPA once
		assertThat(repository.findById(auditoriumId)).contains(auditorium);
		assertThat(txOps.executions.get()).isEqualTo(1);
		verify(jpa, times(1)).findById(auditoriumId);

		// 2nd lookup: cache hit skips both transaction and JPA
		assertThat(repository.findById(auditoriumId)).contains(auditorium);
		assertThat(txOps.executions.get()).isEqualTo(1);
		verify(jpa, times(1)).findById(auditoriumId);

		// After deleteById, next lookup misses cache and hits transaction + JPA again
		repository.deleteById(auditoriumId);
		assertThat(repository.findById(auditoriumId)).contains(auditorium);
		assertThat(txOps.executions.get()).isEqualTo(2);
		verify(jpa, times(2)).findById(auditoriumId);
	}

	private static final class CountingTransactionOperations implements TransactionOperations {

		final AtomicInteger executions = new AtomicInteger();

		@Override
		public <T> T execute(TransactionCallback<T> action) throws TransactionException {
			executions.incrementAndGet();
			return action.doInTransaction(null);
		}
	}
}
