package ccagent;

import org.junit.jupiter.api.Test;
import java.net.*;
import static org.junit.jupiter.api.Assertions.*;

class ProxyTest {
    @Test void parsesSingleAndPerSchemeAddresses() {
        var single = Proxies.parseAddress("127.0.0.1:10808", true);
        assertEquals(1, single.size());
        assertEquals(Proxy.Type.HTTP, single.getFirst().type());
        var addr = (InetSocketAddress) single.getFirst().address();
        assertEquals("127.0.0.1", addr.getHostString());
        assertEquals(10808, addr.getPort());

        var split = (InetSocketAddress) Proxies.parseAddress("http=127.0.0.1:8080;https=127.0.0.1:8443", true).getFirst().address();
        assertEquals("127.0.0.1", split.getHostString());
        assertEquals(8443, split.getPort());
        assertEquals(Proxy.NO_PROXY, Proxies.parseAddress("direct", true).getFirst());
        assertTrue(Proxies.parseAddress("socks5://127.0.0.1:10808", true).isEmpty());
    }

    @Test void respectsExplicitProxyAndLocalBypass() {
        var selector = new Proxies(() -> "http://127.0.0.1:10808");
        assertEquals(Proxy.NO_PROXY, selector.select(URI.create("http://127.0.0.1:12345/auth/callback")).getFirst());
        var chosen = (InetSocketAddress) selector.select(URI.create("https://auth.openai.com/api/accounts/oauth/token")).getFirst().address();
        assertEquals("127.0.0.1", chosen.getHostString());
        assertEquals(10808, chosen.getPort());
        assertTrue(Proxies.bypassed("192.168.1.5", "localhost;192.168.*;<local>"));
        assertFalse(Proxies.bypassed("auth.openai.com", "localhost;192.168.*;<local>"));
    }

    @Test void describesNullMessageExceptionsClearly() {
        var text = OpenAI.describe(new ConnectException());
        assertFalse(text.contains("null"));
        assertTrue(text.contains("ConnectException"));
    }
}
