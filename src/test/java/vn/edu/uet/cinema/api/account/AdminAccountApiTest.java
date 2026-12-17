package vn.edu.uet.cinema.api.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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
class AdminAccountApiTest {

    private static final AtomicInteger CLIENT_OCTET = new AtomicInteger(1);

    @Autowired
    MockMvc mvc;

    @Test
    void adminManagementAndPasswordEndpointsRequireAuthenticationAndRole() throws Exception {
        mvc.perform(get("/api/admin/admins"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/admin/admins")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson("unauth-admin@cinema.local", "password123", "Unauth Admin")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/me/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(passwordJson("oldPass123", "newPass456")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        register("non-admin-customer@example.com", "password123", "Customer");
        Session customer = login("non-admin-customer@example.com", "password123");

        mvc.perform(get("/api/admin/admins")
                        .header("Authorization", "Bearer " + customer.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/admin/admins")
                        .header("Authorization", "Bearer " + customer.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson("blocked-admin@cinema.local", "password123", "Blocked Admin")))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void createAndListAdminsSupportPaginationRejectDuplicateAndRecordAudit() throws Exception {
        Session admin = login("admin@cinema.local", "admin12345");

        String createdOne = mvc.perform(post("/api/admin/admins")
                        .header("Authorization", "Bearer " + admin.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson("admin-page-1@cinema.local", "adminPass123", "Admin One")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value("admin-page-1@cinema.local"))
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andReturn().getResponse().getContentAsString();
        String adminOneId = JsonPath.read(createdOne, "$.id");

        mvc.perform(post("/api/admin/admins")
                        .header("Authorization", "Bearer " + admin.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson("admin-page-2@cinema.local", "adminPass123", "Admin Two")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value("admin-page-2@cinema.local"))
                .andExpect(jsonPath("$.role").value("ADMIN"));

        mvc.perform(post("/api/admin/admins")
                        .header("Authorization", "Bearer " + admin.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson("admin-page-1@cinema.local", "otherPass123", "Duplicate Admin")))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/admin/admins")
                        .header("Authorization", "Bearer " + admin.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson("invalid-admin@cinema.local", "short", "Invalid Admin")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        String firstPage = mvc.perform(get("/api/admin/admins?page=1&size=2")
                        .header("Authorization", "Bearer " + admin.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalItems").value(greaterThanOrEqualTo(3)))
                .andReturn().getResponse().getContentAsString();

        String secondPage = mvc.perform(get("/api/admin/admins?page=2&size=2")
                        .header("Authorization", "Bearer " + admin.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(greaterThanOrEqualTo(1)))
                .andReturn().getResponse().getContentAsString();

        List<String> page1Ids = JsonPath.read(firstPage, "$.items[*].id");
        List<String> page2Ids = JsonPath.read(secondPage, "$.items[*].id");
        assertThat(page1Ids).doesNotContainAnyElementsOf(page2Ids);

        String allAdmins = mvc.perform(get("/api/admin/admins?page=1&size=100")
                        .header("Authorization", "Bearer " + admin.accessToken()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        List<String> emails = JsonPath.read(allAdmins, "$.items[*].email");
        List<String> roles = JsonPath.read(allAdmins, "$.items[*].role");
        assertThat(emails).contains("admin@cinema.local", "admin-page-1@cinema.local", "admin-page-2@cinema.local");
        assertThat(roles).containsOnly("ADMIN");

        String auditBody = fetchAuditLogs(admin.accessToken());
        List<String> actions = JsonPath.read(auditBody, "$.items[?(@.targetId == '" + adminOneId + "')].action");
        assertThat(actions).contains("CREATE_ADMIN");
    }

    @Test
    void changePasswordRevokesRefreshTokensAndAuditsAdminOnly() throws Exception {
        Session rootAdmin = login("admin@cinema.local", "admin12345");

        String createdAdmin = mvc.perform(post("/api/admin/admins")
                        .header("Authorization", "Bearer " + rootAdmin.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson("admin-pw@cinema.local", "oldAdminPass123", "Password Admin")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String newAdminId = JsonPath.read(createdAdmin, "$.id");

        Session newAdmin = login("admin-pw@cinema.local", "oldAdminPass123");

        mvc.perform(post("/api/me/password")
                        .header("Authorization", "Bearer " + newAdmin.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(passwordJson("wrongPassword", "newAdminPass456")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/me/password")
                        .header("Authorization", "Bearer " + newAdmin.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(passwordJson("oldAdminPass123", "newAdminPass456")))
                .andExpect(status().isNoContent());

        mvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(nextIp());
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"%s\"}".formatted(newAdmin.refreshToken())))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr(nextIp());
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson("admin-pw@cinema.local", "oldAdminPass123")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        Session reloggedAdmin = login("admin-pw@cinema.local", "newAdminPass456");
        mvc.perform(get("/api/admin/admins")
                        .header("Authorization", "Bearer " + reloggedAdmin.accessToken()))
                .andExpect(status().isOk());

        String customerBody = register("pw-customer@example.com", "oldCustomer123", "PW Customer");
        String customerId = JsonPath.read(customerBody, "$.id");
        Session customer = login("pw-customer@example.com", "oldCustomer123");

        mvc.perform(post("/api/me/password")
                        .header("Authorization", "Bearer " + customer.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(passwordJson("oldCustomer123", "newCustomer456")))
                .andExpect(status().isNoContent());

        mvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(nextIp());
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"%s\"}".formatted(customer.refreshToken())))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        login("pw-customer@example.com", "newCustomer456");

        String auditBody = fetchAuditLogs(rootAdmin.accessToken());
        List<String> adminActions = JsonPath.read(auditBody, "$.items[?(@.targetId == '" + newAdminId + "')].action");
        List<String> customerActions = JsonPath.read(auditBody, "$.items[?(@.targetId == '" + customerId + "')].action");
        assertThat(adminActions).contains("CREATE_ADMIN", "CHANGE_PASSWORD");
        assertThat(customerActions).isEmpty();
        assertThat(auditBody).doesNotContain("oldAdminPass123", "newAdminPass456", "oldCustomer123", "newCustomer456");
    }

    private String fetchAuditLogs(String adminToken) throws Exception {
        return mvc.perform(get("/api/admin/audit-logs?page=1&size=100")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String register(String email, String password, String fullName) throws Exception {
        return mvc.perform(post("/api/auth/register")
                        .with(req -> {
                            req.setRemoteAddr(nextIp());
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(accountJson(email, password, fullName)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    private Session login(String email, String password) throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr(nextIp());
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson(email, password)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return new Session(JsonPath.read(body, "$.accessToken"), JsonPath.read(body, "$.refreshToken"));
    }

    private static String nextIp() {
        return "10.91.1." + CLIENT_OCTET.getAndIncrement();
    }

    private static String accountJson(String email, String password, String fullName) {
        return "{\"email\":\"%s\",\"password\":\"%s\",\"fullName\":\"%s\"}".formatted(email, password, fullName);
    }

    private static String loginJson(String email, String password) {
        return "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password);
    }

    private static String passwordJson(String currentPassword, String newPassword) {
        return "{\"currentPassword\":\"%s\",\"newPassword\":\"%s\"}".formatted(currentPassword, newPassword);
    }

    private record Session(String accessToken, String refreshToken) {
    }
}