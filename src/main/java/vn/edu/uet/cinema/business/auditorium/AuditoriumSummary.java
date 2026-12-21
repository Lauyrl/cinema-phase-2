package vn.edu.uet.cinema.business.auditorium;

import java.util.UUID;

public record AuditoriumSummary(UUID id, UUID cinemaId, String name, int rows, int seatsPerRow) {
}
