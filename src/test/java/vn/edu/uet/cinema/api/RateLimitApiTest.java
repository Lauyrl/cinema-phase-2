package vn.edu.uet.cinema.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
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
class RateLimitApiTest {

	@Autowired
	MockMvc mvc;

	@Test
	void loginEndpointRateLimitsPerIpAfterTenRequests() throws Exception {
		String body = "{\"email\":\"nobody@example.com\",\"password\":\"wrong-password\"}";
		for (int i = 0; i < 10; i++) {
			mvc.perform(post("/api/auth/login").with(req -> {
					req.setRemoteAddr("198.51.100.10");
					return req;
				}).contentType(MediaType.APPLICATION_JSON).content(body))
				.andExpect(status().isUnauthorized());
		}

		mvc.perform(post("/api/auth/login").with(req -> {
				req.setRemoteAddr("198.51.100.10");
				return req;
			}).contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isTooManyRequests())
			.andExpect(header().string("Retry-After", "60"))
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.title").value("Too Many Requests"))
			.andExpect(jsonPath("$.status").value(429));

		mvc.perform(post("/api/auth/login").with(req -> {
				req.setRemoteAddr("198.51.100.11");
				return req;
			}).contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isUnauthorized());
	}

	@Test
	void seatHoldEndpointRateLimitsPerIpAfterTwentyRequests() throws Exception {
		String token = registerAndLogin("ratelimit-hold-" + UUID.randomUUID() + "@example.com", "198.51.100.21");
		for (int i = 0; i < 20; i++) {
			mvc.perform(post("/api/bookings").with(req -> {
					req.setRemoteAddr("198.51.100.20");
					return req;
				}).header("Authorization", "Bearer " + token)
					.contentType(MediaType.APPLICATION_JSON).content("{}"))
				.andExpect(status().isBadRequest());
		}

		mvc.perform(post("/api/bookings").with(req -> {
				req.setRemoteAddr("198.51.100.20");
				return req;
			}).header("Authorization", "Bearer " + token)
				.contentType(MediaType.APPLICATION_JSON).content("{}"))
			.andExpect(status().isTooManyRequests())
			.andExpect(header().string("Retry-After", "60"))
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
	}

	@Test
	void authenticatedRequestsRateLimitPerAccountAfterNinetyRequests() throws Exception {
		String token = registerAndLogin("ratelimit-acct-" + UUID.randomUUID() + "@example.com", "198.51.100.30");
		for (int i = 0; i < 90; i++) {
			String ip = "198.51.101." + (i + 1);
			mvc.perform(get("/api/me").with(req -> {
					req.setRemoteAddr(ip);
					return req;
				}).header("Authorization", "Bearer " + token))
				.andExpect(status().isOk());
		}

		mvc.perform(get("/api/me").with(req -> {
				req.setRemoteAddr("198.51.101.200");
				return req;
			}).header("Authorization", "Bearer " + token))
			.andExpect(status().isTooManyRequests())
			.andExpect(header().string("Retry-After", "60"))
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
	}

	@Test
	void resendVerificationRateLimitsPerIpAfterFiveRequests() throws Exception {
		String body = "{\"email\":\"nobody@example.com\"}";
		for (int i = 0; i < 5; i++) {
			mvc.perform(post("/api/auth/resend-verification").with(req -> {
					req.setRemoteAddr("198.51.100.40");
					return req;
				}).contentType(MediaType.APPLICATION_JSON).content(body))
				.andExpect(status().isNoContent());
		}

		mvc.perform(post("/api/auth/resend-verification").with(req -> {
				req.setRemoteAddr("198.51.100.40");
				return req;
			}).contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isTooManyRequests())
			.andExpect(header().string("Retry-After", "60"))
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
	}

	private String registerAndLogin(String email, String ip) throws Exception {
		mvc.perform(post("/api/auth/register").with(req -> {
				req.setRemoteAddr(ip);
				return req;
			}).contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"password123\",\"fullName\":\"Rate Limit\"}".formatted(email)))
			.andExpect(status().isCreated());
		String body = mvc.perform(post("/api/auth/login").with(req -> {
				req.setRemoteAddr(ip);
				return req;
			}).contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"password123\"}".formatted(email)))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.accessToken");
	}
}
