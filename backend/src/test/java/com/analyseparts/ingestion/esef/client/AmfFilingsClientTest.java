package com.analyseparts.ingestion.esef.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AmfFilingsClientTest {

    private MockRestServiceServer server;
    private AmfFilingsClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new AmfFilingsClient(builder, "https://amf.test");
    }

    @Test
    void refusesDownloadOutsideAllowedHosts() {
        assertThatThrownBy(() -> client.download("http://amf.test/paquet.zip"))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("Adresse de téléchargement refusée : amf.test");
        assertThatThrownBy(() -> client.download("https://ailleurs.example/paquet.zip"))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("Adresse de téléchargement refusée : ailleurs.example");
        server.verify(); // aucune requête émise
    }

    @Test
    void downloadsFromTheBaseUrlHost() {
        server.expect(requestTo("https://amf.test/paquet.zip"))
                .andRespond(withSuccess(new byte[] {1, 2, 3}, MediaType.APPLICATION_OCTET_STREAM));

        assertThat(client.download("https://amf.test/paquet.zip")).containsExactly(1, 2, 3);
    }

    @Test
    void ignoresAMalformedIsin() {
        assertThat(client.findHalfYearReports("FR1234", null, LocalDate.of(2026, 1, 1))).isEmpty();
        server.verify(); // aucune requête émise
    }

    @Test
    void ignoresAMalformedLei() {
        server.expect(requestTo(not(containsString("identificationsociete_iso_cd_lei"))))
                .andRespond(withSuccess("{\"results\":[]}", MediaType.APPLICATION_JSON));

        assertThat(client.findHalfYearReports("FR0000120271", "court", LocalDate.of(2026, 1, 1))).isEmpty();
    }

    @Test
    void keepsAWellFormedLei() {
        server.expect(requestTo(containsString("identificationsociete_iso_cd_lei")))
                .andRespond(withSuccess("{\"results\":[]}", MediaType.APPLICATION_JSON));

        assertThat(client.findHalfYearReports("FR0000120271", "969500T6MICE8R6YUG36", LocalDate.of(2026, 1, 1)))
                .isEmpty();
    }
}
