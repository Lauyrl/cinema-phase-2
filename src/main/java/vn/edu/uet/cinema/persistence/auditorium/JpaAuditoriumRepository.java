package vn.edu.uet.cinema.persistence.auditorium;

import static vn.edu.uet.cinema.persistence.ConstraintViolations.hasConstraint;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.AuditoriumNameTakenException;
import vn.edu.uet.cinema.business.auditorium.AuditoriumRepository;

@Repository
class JpaAuditoriumRepository implements AuditoriumRepository {

	private static final long CACHE_SIZE = 100;
	private static final Duration CACHE_DURATION = Duration.ofHours(2);

	private final AuditoriumEntityRepository jpa;
	private final Cache<UUID, Auditorium> auditoriumCache = Caffeine.newBuilder()
		.maximumSize(CACHE_SIZE)
		.expireAfterAccess(CACHE_DURATION)
		.build();

	JpaAuditoriumRepository(AuditoriumEntityRepository jpa) {
		this.jpa = jpa;
	}

	@Override
	@Transactional(readOnly = true)
	public List<Auditorium> findByCinemaId(UUID cinemaId) {
		return jpa.findByCinemaId(cinemaId).stream().map(AuditoriumEntity::toAuditorium).toList();
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<Auditorium> findById(UUID id) {
		return getCachedAuditorium(id);
	}

	@Override
	public boolean existsByCinemaId(UUID cinemaId) {
		return jpa.existsByCinemaId(cinemaId);
	}

	@Override
	public boolean existsByCinemaIdAndName(UUID cinemaId, String name) {
		return jpa.existsByCinemaIdAndName(cinemaId, name);
	}

	@Override
	@Transactional
	public Auditorium save(Auditorium auditorium) {
		try {
			Auditorium saved = jpa.saveAndFlush(AuditoriumEntity.from(auditorium)).toAuditorium();
			auditoriumCache.put(saved.id(), saved);
			return saved;
		} catch (DataIntegrityViolationException e) {
			if (hasConstraint(e, "uq_auditorium_cinema_name")) {
				throw new AuditoriumNameTakenException();
			}
			throw e;
		}
	}

	@Override
	@Transactional
	public void deleteById(UUID id) {
		try {
			jpa.deleteById(id);
			jpa.flush();
			auditoriumCache.invalidate(id);
		} catch (DataIntegrityViolationException e) {
			if (hasConstraint(e, "fk_showtime_auditorium")) {
				throw new ConflictException("Auditorium has Showtimes");
			}
			throw e;
		}
	}

	private Optional<Auditorium> getCachedAuditorium(UUID id) {
		return Optional.ofNullable(
			auditoriumCache.get(
				id, key -> jpa
						.findById(key)                         // Optional.empty() if not found
						.map(AuditoriumEntity::toAuditorium)   // Optional.empty().map(...) = Optional.empty()
						.orElse(null)                          // caffiene does not cache null values
			)
		);
	}
}
