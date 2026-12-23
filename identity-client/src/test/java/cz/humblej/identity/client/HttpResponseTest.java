package cz.humblej.identity.client;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.*;

public class HttpResponseTest {
    @Test
    public void singleHeaderIgnoresStatusLineAndRejectsDuplicatesAcrossCaseVariants() {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put(null, Collections.singletonList("HTTP/1.1 429 Too Many Requests"));
        headers.put("rETRY-After", Collections.singletonList("  12  "));
        HttpTransport.Response response = new HttpTransport.Response(429, new byte[0], headers);
        assertEquals("12", response.singleHeader("Retry-After"));
        assertNull(response.singleHeader("missing"));
        headers.put("Retry-After", Collections.singletonList("12"));
        assertNull(response.singleHeader("Retry-After"));
        headers.remove("Retry-After");
        headers.put("rETRY-After", Arrays.asList("1", "2"));
        assertNull(response.singleHeader("Retry-After"));
        headers.put("rETRY-After", Collections.singletonList(" "));
        assertNull(response.singleHeader("Retry-After"));
    }
}
