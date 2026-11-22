package se.fysiksektionen.keycloak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.models.UserModel;

class SheetsSyncTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void exportsAllUsersAndPreservesCustomAttributeValues() throws Exception {
        UserModel enabled = user("2", true, Map.of("multi", List.of("a", "b"), "name", List.of("=1+1")));
        UserModel disabled = user("1", false, Map.of("multi", List.of("x,y")));
        List<List<String>> rows = SheetsSync.rows(Stream.of(enabled, disabled));
        assertEquals(List.of("id", "username", "firstName", "lastName", "email",
                "emailVerified", "enabled", "createdTimestamp", "attribute:multi", "attribute:name"), rows.get(0));
        assertEquals("1", rows.get(1).get(0));
        assertEquals("false", rows.get(1).get(6));
        assertEquals("[\"x,y\"]", rows.get(1).get(8));
        assertEquals("", rows.get(1).get(9));
        assertEquals("[\"a\",\"b\"]", rows.get(2).get(8));
        assertEquals("[\"=1+1\"]", rows.get(2).get(9));
        assertEquals(1, SheetsSync.rows(Stream.empty()).size());
    }

    @Test
    void signsAndSendsAtomicReplacementAndRejectsMissingSheet(@TempDir Path temp) throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(keys.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        Path credentials = temp.resolve("service-account.json");
        Files.writeString(credentials, JSON.writeValueAsString(Map.of("client_email", "test@example.com", "private_key", pem)));

        AtomicReference<String> assertion = new AtomicReference<>();
        AtomicReference<JsonNode> update = new AtomicReference<>();
        AtomicBoolean failUpdate = new AtomicBoolean();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertion.set(body.substring(body.indexOf("&assertion=") + "&assertion=".length()));
            byte[] response = "{\"access_token\":\"test-token\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/sheets/", exchange -> {
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            String response;
            if (exchange.getRequestMethod().equals("GET")) {
                response = "{\"sheets\":[{\"properties\":{\"sheetId\":42,\"title\":\"Users\","
                        + "\"gridProperties\":{\"rowCount\":1,\"columnCount\":1}}}]}";
            } else {
                update.set(JSON.readTree(exchange.getRequestBody()));
                if (failUpdate.get()) {
                    exchange.sendResponseHeaders(403, -1);
                    exchange.close();
                    return;
                }
                response = "{}";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SheetsSync sync = new SheetsSync(base + "/token", base + "/sheets/");
            Instant before = Instant.now().minusSeconds(1);
            sync.write("id", "Users", credentials.toString(), List.of(List.of("name", "extra"), List.of("=1+1", "x")));
            Instant after = Instant.now().plusSeconds(1);
            String[] jwt = assertion.get().split("\\.");
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(keys.getPublic());
            verifier.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
            assertTrue(verifier.verify(Base64.getUrlDecoder().decode(jwt[2])));
            JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(jwt[1]));
            assertEquals(base + "/token", claims.path("aud").asText());
            JsonNode requests = update.get().path("requests");
            assertEquals(3, requests.size());
            assertEquals(2, requests.get(0).path("appendDimension").path("length").asInt());
            assertEquals(1, requests.get(1).path("appendDimension").path("length").asInt());
            JsonNode replacement = requests.get(2).path("updateCells");
            assertEquals(42, replacement.path("range").path("sheetId").asInt());
            assertEquals(1, replacement.path("range").size());
            assertEquals("userEnteredValue", replacement.path("fields").asText());
            String syncTime = replacement.path("rows").get(0).path("values").get(0)
                    .path("userEnteredValue").path("stringValue").asText();
            assertTrue(syncTime.matches("Last sync at \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} UTC"));
            Instant timestamp = LocalDateTime.parse(syncTime.substring(13, 32),
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).toInstant(ZoneOffset.UTC);
            assertTrue(!timestamp.isBefore(before) && !timestamp.isAfter(after));
            assertEquals("name", replacement.path("rows").get(1).path("values").get(0)
                    .path("userEnteredValue").path("stringValue").asText());
            assertEquals("=1+1", replacement.path("rows").get(2).path("values").get(0)
                    .path("userEnteredValue").path("stringValue").asText());
            update.set(null);
            assertThrows(IOException.class, () -> sync.write("id", "Missing", credentials.toString(), List.of(List.of("x"))));
            assertNull(update.get());
            failUpdate.set(true);
            assertThrows(IOException.class, () -> sync.write("id", "Users", credentials.toString(), List.of(List.of("x"))));
        } finally {
            server.stop(0);
        }
    }

    private static UserModel user(String id, boolean enabled, Map<String, List<String>> attributes) {
        return (UserModel) Proxy.newProxyInstance(UserModel.class.getClassLoader(), new Class<?>[]{UserModel.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId", "getUsername" -> id;
                    case "isEnabled" -> enabled;
                    case "isEmailVerified" -> false;
                    case "getAttributes" -> attributes;
                    case "getFirstName", "getLastName", "getEmail", "getCreatedTimestamp" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
