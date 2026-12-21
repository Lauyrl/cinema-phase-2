package vn.edu.uet.cinema.persistence.auditorium;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import vn.edu.uet.cinema.business.auditorium.AuditoriumSummary;

interface AuditoriumEntityRepository extends JpaRepository<AuditoriumEntity, UUID> {

	@Query("""
		select new vn.edu.uet.cinema.business.auditorium.AuditoriumSummary(
			a.id, a.cinemaId, a.name, a.rows, a.seatsPerRow)
		from AuditoriumEntity a
		where a.cinemaId = :cinemaId
		order by a.name asc, a.id asc
		""")
	List<AuditoriumSummary> findSummariesByCinemaId(UUID cinemaId);

	boolean existsByCinemaId(UUID cinemaId);

	boolean existsByCinemaIdAndName(UUID cinemaId, String name);
}
