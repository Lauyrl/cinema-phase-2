package vn.edu.uet.cinema.persistence.auditorium;

import static vn.edu.uet.cinema.persistence.ConstraintViolations.hasConstraint;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.AuditoriumNameTakenException;
import vn.edu.uet.cinema.business.auditorium.AuditoriumRepository;

@Repository
class JpaAuditoriumRepository implements AuditoriumRepository {

	private static final int MAX_CACHE_SIZE = 1_000;

	private final AuditoriumEntityRepository jpa;
	private final ConcurrentHashMap<UUID, Auditorium> layoutCache = new ConcurrentHashMap<>();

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
		Auditorium cached = layoutCache.get(id);
		if (cached != null) {
			return Optional.of(cached);
		}
		Optional<Auditorium> found = jpa.findById(id).map(AuditoriumEntity::toAuditorium);
		found.ifPresent(auditorium -> {
			if (layoutCache.size() < MAX_CACHE_SIZE) {
				layoutCache.putIfAbsent(id, auditorium);
			}
		});
		return found;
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
			if (layoutCache.size() < MAX_CACHE_SIZE || layoutCache.containsKey(saved.id())) {
				layoutCache.put(saved.id(), saved);
			}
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
			layoutCache.remove(id);
		} catch (DataIntegrityViolationException e) {
			if (hasConstraint(e, "fk_showtime_auditorium")) {
				throw new ConflictException("Auditorium has Showtimes");
			}
			throw e;
		}
	}
}
