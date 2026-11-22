package se.fysiksektionen.keycloak;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.models.UserModel;

final class SheetsSync {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String API_URL = "https://sheets.googleapis.com/v4/spreadsheets/";
    private static final DateTimeFormatter SYNC_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String tokenUrl;
    private final String apiUrl;

    SheetsSync() {
        this(TOKEN_URL, API_URL);
    }

    SheetsSync(String tokenUrl, String apiUrl) {
        this.tokenUrl = tokenUrl;
        this.apiUrl = apiUrl;
    }

    static List<List<String>> rows(Stream<UserModel> users) throws IOException {
        List<UserModel> sorted = users.sorted(Comparator.comparing(UserModel::getId)).toList();
        TreeSet<String> attributes = new TreeSet<>();
        for (UserModel user : sorted) {
            attributes.addAll(user.getAttributes().keySet());
        }
        List<String> header = new ArrayList<>(List.of(
                "id", "username", "firstName", "lastName", "email",
                "emailVerified", "enabled", "createdTimestamp"));
        attributes.forEach(name -> header.add("attribute:" + name));
        List<List<String>> rows = new ArrayList<>();
        rows.add(header);
        for (UserModel user : sorted) {
            List<String> row = new ArrayList<>(List.of(
                    text(user.getId()), text(user.getUsername()), text(user.getFirstName()),
                    text(user.getLastName()), text(user.getEmail()),
                    Boolean.toString(user.isEmailVerified()), Boolean.toString(user.isEnabled()),
                    user.getCreatedTimestamp() == null ? "" : user.getCreatedTimestamp().toString()));
            Map<String, List<String>> values = user.getAttributes();
            for (String name : attributes) {
                row.add(values.containsKey(name) ? JSON.writeValueAsString(values.get(name)) : "");
            }
            rows.add(row);
        }
        return rows;
    }

    void write(String spreadsheetId, String sheetName, String credentialsFile, List<List<String>> rows)
            throws Exception {
        JsonNode credentials = JSON.readTree(Files.readString(Path.of(credentialsFile)));
        String token = accessToken(credentials);
        String url = apiUrl + spreadsheetId;
        JsonNode spreadsheet = request("GET", url + "?fields=sheets.properties", token, null);
        JsonNode properties = null;
        for (JsonNode sheet : spreadsheet.path("sheets")) {
            JsonNode candidate = sheet.path("properties");
            if (sheetName.equals(candidate.path("title").asText())) {
                properties = candidate;
                break;
            }
        }
        if (properties == null || !properties.path("sheetId").isInt()
                || !properties.path("gridProperties").path("rowCount").isInt()
                || !properties.path("gridProperties").path("columnCount").isInt()) {
            throw new SyncException("Worksheet not found or is not a grid sheet");
        }
        int sheetId = properties.path("sheetId").asInt();
        int rowCount = properties.path("gridProperties").path("rowCount").asInt();
        int columnCount = properties.path("gridProperties").path("columnCount").asInt();
        List<Object> requests = new ArrayList<>();
        appendDimensions(requests, sheetId, "ROWS", rows.size() + 1 - rowCount);
        appendDimensions(requests, sheetId, "COLUMNS", rows.get(0).size() - columnCount);
        List<Object> rowData = new ArrayList<>();
        List<List<String>> sheetRows = new ArrayList<>();
        sheetRows.add(List.of("Last sync at " + SYNC_TIME.format(Instant.now()) + " UTC"));
        sheetRows.addAll(rows);
        for (List<String> row : sheetRows) {
            List<Object> cells = new ArrayList<>();
            for (String value : row) {
                cells.add(Map.of("userEnteredValue", Map.of("stringValue", value)));
            }
            rowData.add(Map.of("values", cells));
        }
        requests.add(Map.of("updateCells", Map.of(
                "range", Map.of("sheetId", sheetId),
                "rows", rowData,
                "fields", "userEnteredValue")));
        request("POST", url + ":batchUpdate", token, JSON.writeValueAsString(Map.of("requests", requests)));
    }

    private static void appendDimensions(List<Object> requests, int sheetId, String dimension, int count) {
        if (count > 0) {
            requests.add(Map.of("appendDimension", Map.of(
                    "sheetId", sheetId, "dimension", dimension, "length", count)));
        }
    }

    private String accessToken(JsonNode credentials) throws Exception {
        String email = credentials.path("client_email").asText();
        String key = credentials.path("private_key").asText();
        if (email.isBlank() || key.isBlank()) {
            throw new SyncException("Service account credentials are missing client_email or private_key");
        }
        long now = Instant.now().getEpochSecond();
        String header = base64(JSON.writeValueAsBytes(Map.of("alg", "RS256", "typ", "JWT")));
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", email);
        claims.put("scope", "https://www.googleapis.com/auth/spreadsheets");
        claims.put("aud", tokenUrl);
        claims.put("iat", now);
        claims.put("exp", now + 3600);
        String unsigned = header + "." + base64(JSON.writeValueAsBytes(claims));
        String pem = key.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
        var privateKey = KeyFactory.getInstance("RSA").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(privateKey);
        signature.update(unsigned.getBytes(StandardCharsets.US_ASCII));
        String assertion = unsigned + "." + base64(signature.sign());
        String body = "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=" + assertion;
        JsonNode response = request("POST", tokenUrl, null, body);
        String token = response.path("access_token").asText();
        if (token.isBlank()) {
            throw new SyncException("Google token response did not contain an access token");
        }
        return token;
    }

    private JsonNode request(String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", token == null ? "application/x-www-form-urlencoded" : "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new SyncException("Google API request failed with HTTP " + response.statusCode());
        }
        return JSON.readTree(response.body());
    }

    private static String base64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    static final class SyncException extends IOException {
        SyncException(String message) {
            super(message);
        }
    }
}
