package vn.edu.uet.cinema.api.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.uet.cinema.TestcontainersConfiguration;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RefreshTokenApiTest {

	@Autowired
	MockMvc mvc;

	@Test
	void loginRefreshLogoutLifecycle() throws Exception {
		String email = "rt-" + UUID.randomUUID() + "@example.com";
		register(email);

		String loginBody = login(email);
		String access1 = JsonPath.read(loginBody, "$.accessToken");
		String refresh1 = JsonPath.read(loginBody, "$.refreshToken");
		Number expiresIn = JsonPath.read(loginBody, "$.expiresIn");
		assertThat(access1).isNotBlank();
		assertThat(refresh1).isNotBlank();
		assertThat(expiresIn.longValue()).isEqualTo(900L);

		// Refresh rotates token and issues a working access token
		String refreshBody = mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh1 + "\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.tokenType").value("Bearer"))
			.andExpect(jsonPath("$.expiresIn").value(900))
			.andReturn().getResponse().getContentAsString();
		String access2 = JsonPath.read(refreshBody, "$.accessToken");
		String refresh2 = JsonPath.read(refreshBody, "$.refreshToken");
		assertThat(refresh2).isNotEqualTo(refresh1);

		mvc.perform(get("/api/me").header("Authorization", "Bearer " + access2))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.email").value(email));

		// Logout revokes refresh2 (and is idempotent)
		mvc.perform(post("/api/auth/logout")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh2 + "\"}"))
			.andExpect(status().isNoContent());
		mvc.perform(post("/api/auth/logout")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh2 + "\"}"))
			.andExpect(status().isNoContent());

		mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh2 + "\"}"))
			.andExpect(status().isUnauthorized())
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
	}

	@Test
	void reuseDetectionRevokesEntireFamily() throws Exception {
		String email = "reuse-" + UUID.randomUUID() + "@example.com";
		register(email);
		String refresh1 = JsonPath.read(login(email), "$.refreshToken");

		String refreshBody = mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh1 + "\"}"))
			.andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		String refresh2 = JsonPath.read(refreshBody, "$.refreshToken");

		// Reusing refresh1 fails and invalidates refresh2
		mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh1 + "\"}"))
			.andExpect(status().isUnauthorized());

		mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh2 + "\"}"))
			.andExpect(status().isUnauthorized());
	}

	@Test
	void logoutAllRequiresAuthAndRevokesEverySession() throws Exception {
		mvc.perform(post("/api/auth/logout-all"))
			.andExpect(status().isUnauthorized());

		String email = "logoutall-" + UUID.randomUUID() + "@example.com";
		register(email);
		String session1 = login(email);
		String session2 = login(email);
		String access1 = JsonPath.read(session1, "$.accessToken");
		String refresh1 = JsonPath.read(session1, "$.refreshToken");
		String refresh2 = JsonPath.read(session2, "$.refreshToken");

		mvc.perform(post("/api/auth/logout-all").header("Authorization", "Bearer " + access1))
			.andExpect(status().isNoContent());

		mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh1 + "\"}"))
			.andExpect(status().isUnauthorized());
		mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refresh2 + "\"}"))
			.andExpect(status().isUnauthorized());
	}

	@Test
	void concurrentRefreshAllowsAtMostOneWinner() throws Exception {
		String email = "race-" + UUID.randomUUID() + "@example.com";
		register(email);
		String refresh1 = JsonPath.read(login(email), "$.refreshToken");

		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch start = new CountDownLatch(1);
		try {
			Future<Integer> f1 = pool.submit(() -> runRefresh(refresh1, ready, start));
			Future<Integer> f2 = pool.submit(() -> runRefresh(refresh1, ready, start));
			ready.await();
			start.countDown();
			int s1 = f1.get();
			int s2 = f2.get();
			assertThat(new int[]{s1, s2}).containsExactlyInAnyOrder(200, 401);
		} finally {
			pool.shutdownNow();
		}
	}

	private int runRefresh(String refreshToken, CountDownLatch ready, CountDownLatch start) throws Exception {
		ready.countDown();
		start.await();
		return mvc.perform(post("/api/auth/refresh")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refreshToken + "\"}"))
			.andReturn().getResponse().getStatus();
	}

	private void register(String email) throws Exception {
		mvc.perform(post("/api/auth/register")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"password123\",\"fullName\":\"Test User\"}"))
			.andExpect(status().isCreated());
	}

	private static final java.util.concurrent.atomic.AtomicInteger CLIENT_OCTET =
		new java.util.concurrent.atomic.AtomicInteger(1);

	private String login(String email) throws Exception {
		String ip = "10.80.1." + CLIENT_OCTET.getAndIncrement();
		return mvc.perform(post("/api/auth/login")
				.with(req -> {
					req.setRemoteAddr(ip);
					return req;
				})
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"password123\"}"))
			.andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
	}
}
