package com.analyseparts.market.web;

import com.analyseparts.company.persistence.CompanyRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Le direct est borné : au plus {@link QuoteStream#MAX_CONNECTIONS} connexions simultanées, et
 * chaque connexion est limitée à 30 minutes (l'EventSource du navigateur se reconnecte ensuite
 * tout seul, ce qui évite les connexions fantômes d'onglets oubliés).
 */
class QuoteStreamTest {

    @Test
    void auDelaDuPlafondLaConnexionEstRefusee() {
        QuoteStream direct = new QuoteStream(mock(CompanyRepository.class));
        for (int i = 0; i < QuoteStream.MAX_CONNECTIONS; i++) {
            direct.stream();
        }
        assertThatThrownBy(direct::stream).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        assertThat(direct.countConnections()).isEqualTo(QuoteStream.MAX_CONNECTIONS);
    }

    @Test
    void lePlafondTientSousAppelsConcurrents() throws InterruptedException {
        QuoteStream direct = new QuoteStream(mock(CompanyRepository.class));
        int appels = QuoteStream.MAX_CONNECTIONS * 4;
        CountDownLatch depart = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        AtomicInteger refusees = new AtomicInteger();
        try {
            for (int i = 0; i < appels; i++) {
                pool.submit(() -> {
                    try {
                        depart.await();
                        direct.stream();
                    } catch (ResponseStatusException | InterruptedException e) {
                        refusees.incrementAndGet();
                    }
                });
            }
            depart.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(refusees.get()).isEqualTo(appels - QuoteStream.MAX_CONNECTIONS);
        assertThat(direct.countConnections()).isEqualTo(QuoteStream.MAX_CONNECTIONS);
    }
}
