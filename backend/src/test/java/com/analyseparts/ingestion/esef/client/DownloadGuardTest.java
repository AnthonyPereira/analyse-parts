package com.analyseparts.ingestion.esef.client;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientException;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DownloadGuardTest {

    private final DownloadGuard guard = new DownloadGuard("filings.xbrl.org", "https://xbrl.test");

    @Test
    void acceptsAllowedHostsAndRelativePaths() {
        assertThatCode(() -> guard.check("https://filings.xbrl.org/a.json")).doesNotThrowAnyException();
        assertThatCode(() -> guard.check("/LEI/2025/a.json")).doesNotThrowAnyException();
        assertThatCode(() -> guard.check("/LEI/2025/nom avec espace.json")).doesNotThrowAnyException();
    }

    @Test
    void refusesOtherHostsSchemesAndProtocolRelativeAddresses() {
        for (String url : new String[]{"http://filings.xbrl.org/a", "https://192.168.1.1/a",
                "//192.168.1.1/a", "file:///etc/passwd", "https://evil.test/a b"}) {
            assertThatThrownBy(() -> guard.check(url)).isInstanceOf(RestClientException.class);
        }
    }
}
