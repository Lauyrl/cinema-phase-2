package vn.edu.uet.cinema.business.auditorium;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** In-memory {@link AuditoriumRepository} for business tests. */
public class InMemoryAuditoriums implements AuditoriumRepository {

	private final Map<UUID, Auditorium> rows = new LinkedHashMap<>();

	@Override
	public List<AuditoriumSummary> findSummariesByCinemaId(UUID cinemaId) {
		return rows.values().stream()
			.filter(a -> a.cinemaId().equals(cinemaId))
			.map(a -> new AuditoriumSummary(a.id(), a.cinemaId(), a.name(), a.rows(), a.seatsPerRow()))
			.toList();
	}

	@Override
	public Optional<Auditorium> findById(UUID id) {
		return Optional.ofNullable(rows.get(id));
	}

	@Override
	public boolean existsByCinemaId(UUID cinemaId) {
		return rows.values().stream().anyMatch(a -> a.cinemaId().equals(cinemaId));
	}

	@Override
	public boolean existsByCinemaIdAndName(UUID cinemaId, String name) {
		return rows.values().stream().anyMatch(a -> a.cinemaId().equals(cinemaId) && a.name().equals(name));
	}

	@Override
	public Auditorium save(Auditorium auditorium) {
		rows.put(auditorium.id(), auditorium);
		return auditorium;
	}

	@Override
	public void deleteById(UUID id) {
		rows.remove(id);
	}
}
