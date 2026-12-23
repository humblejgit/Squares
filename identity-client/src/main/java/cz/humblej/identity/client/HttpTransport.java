package cz.humblej.identity.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class HttpTransport {
    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
    private static final int READ_TIMEOUT_MILLIS = 20_000;

    public Response get(URI uri, String bearerToken) throws IOException {
        HttpURLConnection connection = open(uri, "GET");
        if (bearerToken != null) {
            connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        return execute(connection, null);
    }

    public Response postForm(URI uri, String form) throws IOException {
        HttpURLConnection connection = open(uri, "POST");
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        return execute(connection, form.getBytes(StandardCharsets.UTF_8));
    }

    public Response putJson(URI uri, String json, String bearerToken) throws IOException {
        return putJson(uri, json, bearerToken, Collections.<String, String>emptyMap());
    }

    public Response putJson(URI uri, String json, String bearerToken,
                            Map<String, String> headers) throws IOException {
        HttpURLConnection connection = open(uri, "PUT");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "application/json, application/problem+json");
        connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        return execute(connection, json.getBytes(StandardCharsets.UTF_8));
    }

    private static HttpURLConnection open(URI uri, String method) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
        connection.setReadTimeout(READ_TIMEOUT_MILLIS);
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/json, application/problem+json");
        connection.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag());
        return connection;
    }

    private static Response execute(HttpURLConnection connection, byte[] body) throws IOException {
        try {
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            }

            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            byte[] responseBody = stream == null ? new byte[0] : readAll(stream);
            return new Response(status, responseBody, connection.getHeaderFields());
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = stream.read(buffer)) >= 0) {
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    public static final class Response {
        private final int status;
        private final byte[] body;
        private final Map<String, List<String>> headers;

        Response(int status, byte[] body, Map<String, List<String>> headers) {
            this.status = status;
            this.body = body;
            this.headers = headers == null ? Collections.<String, List<String>>emptyMap() : headers;
        }

        /** Only a single, non-empty field value is unambiguous. */
        public String singleHeader(String name) {
            String value = null;
            for (Map.Entry<String, List<String>> field : headers.entrySet()) {
                if (name.equalsIgnoreCase(field.getKey())) {
                    List<String> values = field.getValue();
                    if (value != null || values == null || values.size() != 1 || values.get(0) == null) {
                        return null;
                    }
                    value = values.get(0).trim();
                }
            }
            return value == null || value.isEmpty() ? null : value;
        }

        public int status() {
            return status;
        }

        public byte[] body() {
            return body;
        }

        public Map<String, List<String>> headers() {
            return headers;
        }
    }
}
