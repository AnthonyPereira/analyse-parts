package com.analyseparts.ingestion.esef.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Client de filings.xbrl.org (XBRL International) : index des rapports ESEF déposés en Europe,
 * et chaque rapport converti au format xBRL-JSON.
 * <p>
 * ESEF (European Single Electronic Format) : depuis 2021, les sociétés cotées de l'UE publient
 * leur rapport annuel en XHTML avec des balises XBRL. Chaque chiffre des états financiers y est
 * étiqueté avec un concept de la taxonomie IFRS, ce qui le rend lisible par une machine.
 * <p>
 * Service gratuit et limité en débit (réponse 429 sans indication de délai) : on espace les
 * requêtes et on réessaie après une attente croissante en cas de refus.
 */
@Component
public class FilingsXbrlClient {

    private static final Logger log = LoggerFactory.getLogger(FilingsXbrlClient.class);

    static final String DEFAULT_ALLOWED_HOSTS =
            "www.info-financiere.gouv.fr,fr.ftp.opendatasoft.com,filings.xbrl.org,www.aperam.com";

    /** Plafond d'un téléchargement binaire : 200 Mo. */
    static final int MAX_BYTES = 200 * 1024 * 1024;

    private final RestClient restClient;
    private final Duration minInterval;
    private final List<Duration> backoff;
    private final DownloadGuard guard;
    private long lastRequestAt;

    @Autowired
    public FilingsXbrlClient(RestClient.Builder builder,
                             @Value("${analyse-parts.esef.base-url:https://filings.xbrl.org}") String baseUrl,
                             @Value("${analyse-parts.esef.min-interval:2s}") Duration minInterval,
                             @Value("${analyse-parts.esef.backoff:30s,60s,120s}") List<Duration> backoff,
                             @Value("${analyse-parts.download.allowed-hosts:" + DEFAULT_ALLOWED_HOSTS + "}")
                             String allowedHosts) {
        this(allowedHosts, builder.requestFactory(DownloadGuard.noRedirects()), baseUrl, minInterval, backoff);
    }

    private FilingsXbrlClient(String allowedHosts, RestClient.Builder builder, String baseUrl,
                              Duration minInterval, List<Duration> backoff) {
        this.restClient = builder.baseUrl(baseUrl)
                .defaultHeader("User-Agent", "analyse-parts/0.1")
                .build();
        this.minInterval = minInterval;
        this.backoff = backoff;
        this.guard = new DownloadGuard(allowedHosts, baseUrl);
    }

    /** Pour les tests, sans liste blanche configurée : l'hôte de l'URL de base suffit. */
    public FilingsXbrlClient(RestClient.Builder builder, String baseUrl, Duration minInterval, List<Duration> backoff) {
        this(DEFAULT_ALLOWED_HOSTS, builder, baseUrl, minInterval, backoff);
    }

    /** Une entrée de l'index. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FilingInfo(
            @JsonProperty("fxo_id") String fxoId,
            @JsonProperty("period_end") String periodEnd,
            String country,
            @JsonProperty("json_url") String jsonUrl,
            @JsonProperty("error_count") Integer errorCount,
            @JsonProperty("date_added") String dateAdded,
            @JsonProperty("report_url") String reportUrl) {

        public FilingInfo(String fxoId, String periodEnd, String country, String jsonUrl, Integer errorCount,
                          String dateAdded) {
            this(fxoId, periodEnd, country, jsonUrl, errorCount, dateAdded, null);
        }
    }

    /** Tous les rapports d'une entité, identifiée par son LEI. */
    public List<FilingInfo> listFilings(String lei) {
        String filter = "[{\"name\":\"entity.identifier\",\"op\":\"eq\",\"val\":\"" + lei + "\"}]";
        IndexResponse response = call(() -> restClient.get()
                .uri(b -> b.path("/api/filings")
                        .queryParam("filter", "{filter}")
                        .queryParam("page[size]", "100")
                        .build(filter))
                .retrieve()
                .body(IndexResponse.class));
        if (response == null || response.data() == null) {
            return List.of();
        }
        return response.data().stream().map(IndexItem::attributes).toList();
    }

    /**
     * Un émetteur de l'index et la clôture de son rapport le plus récent.
     *
     * @param country pays déclaré dans l'index (celui de l'autorité de dépôt)
     */
    public record Issuer(String lei, String name, String country, String latestPeriodEnd) {
    }

    /**
     * Tous les émetteurs de l'index (plus de 7 000, dont beaucoup n'ont que des obligations), par
     * pages de 1 000 rapports : une trentaine de requêtes (ADR 0020).
     */
    public List<Issuer> listIssuers() {
        Map<String, Issuer> byLei = new java.util.LinkedHashMap<>();
        for (int page = 1; ; page++) {
            int number = page;
            IssuerPage response = call(() -> restClient.get()
                    .uri(b -> b.path("/api/filings")
                            .queryParam("page[size]", "1000")
                            .queryParam("page[number]", number)
                            .queryParam("include", "entity")
                            .queryParam("fields[filing]", "country,period_end,entity")
                            .build())
                    .retrieve()
                    .body(IssuerPage.class));
            if (response == null || response.data() == null || response.data().isEmpty()) {
                break;
            }
            Map<String, IssuerEntity> entities = new HashMap<>();
            if (response.included() != null) {
                response.included().forEach(e -> entities.put(e.id(), e));
            }
            for (IssuerFiling f : response.data()) {
                IssuerEntity e = f.relationships() == null || f.relationships().entity() == null
                        || f.relationships().entity().data() == null
                        ? null : entities.get(f.relationships().entity().data().id());
                if (e == null || e.attributes() == null || e.attributes().identifier() == null
                        || f.attributes() == null || f.attributes().periodEnd() == null) {
                    continue;
                }
                Issuer seen = byLei.get(e.attributes().identifier());
                if (seen == null || seen.latestPeriodEnd().compareTo(f.attributes().periodEnd()) < 0) {
                    byLei.put(e.attributes().identifier(), new Issuer(e.attributes().identifier(),
                            e.attributes().name(), f.attributes().country(), f.attributes().periodEnd()));
                }
            }
            if (response.data().size() < 1000) {
                break;
            }
        }
        log.info("Index ESEF : {} émetteurs", byLei.size());
        return List.copyOf(byLei.values());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerPage(List<IssuerFiling> data, List<IssuerEntity> included) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerFiling(IssuerFilingAttributes attributes, IssuerRelationships relationships) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerFilingAttributes(String country, @JsonProperty("period_end") String periodEnd) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerRelationships(IssuerLink entity) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerLink(IssuerRef data) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerRef(String id) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerEntity(String id, IssuerEntityAttributes attributes) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IssuerEntityAttributes(String identifier, String name) {
    }

    /** Télécharge un rapport au format xBRL-JSON (souvent 5 à 25 Mo, à cause des annexes en texte). */
    public XbrlJson download(String jsonUrl) {
        guard.check(jsonUrl);
        return call(() -> restClient.get().uri(jsonUrl).retrieve()
                .onStatus(status -> status.is3xxRedirection(),
                        (request, response) -> DownloadGuard.refuseRedirect(response.getStatusCode()))
                .body(XbrlJson.class));
    }

    /**
     * Le rapport XHTML lisible d'un dépôt, à partir de l'adresse de son xBRL-JSON.
     * <p>
     * Son adresse ne se devine pas : le dossier, le nom et l'extension (.xhtml ou .html) varient
     * d'un dépôt à l'autre ({@code …/bnp-2025-12-31-1/reports/bnp-2025-12-31-1-fr.html}). On la
     * demande donc à l'index ({@code report_url}), retrouvé par le LEI, premier segment de l'adresse.
     * L'ancienne devinette ({@code …/nom/reports/nom.xhtml}) ne sert que si l'index ne connaît pas le dépôt.
     */
    public byte[] downloadReport(String jsonUrl) {
        guard.check(jsonUrl);
        String reportUrl = resolveReportUrl(jsonUrl);
        guard.check(reportUrl);
        return call(() -> restClient.get().uri(reportUrl).exchange((request, response) -> {
            if (response.getStatusCode().isError()) {
                throw response.createException(); // mêmes exceptions que retrieve() sur 4xx/5xx
            }
            DownloadGuard.refuseRedirect(response.getStatusCode());
            byte[] body = response.getBody().readNBytes(MAX_BYTES + 1);
            if (body.length > MAX_BYTES) {
                throw new RestClientException("Téléchargement trop volumineux : " + reportUrl);
            }
            return body;
        }));
    }

    String resolveReportUrl(String jsonUrl) {
        String lei = jsonUrl.substring(1, jsonUrl.indexOf('/', 1));
        return listFilings(lei).stream()
                .filter(f -> jsonUrl.equals(f.jsonUrl()) && f.reportUrl() != null)
                .map(FilingInfo::reportUrl)
                .findFirst()
                .orElseGet(() -> {
                    String base = jsonUrl.substring(0, jsonUrl.length() - ".json".length());
                    String name = base.substring(base.lastIndexOf('/') + 1);
                    return base + "/reports/" + name + ".xhtml";
                });
    }

    /** Espace les requêtes et réessaie sur "429 Too Many Requests". */
    private synchronized <T> T call(Supplier<T> request) {
        for (int attempt = 0; ; attempt++) {
            waitForSlot();
            try {
                return request.get();
            } catch (HttpClientErrorException.TooManyRequests e) {
                if (attempt >= backoff.size()) {
                    throw e;
                }
                Duration wait = backoff.get(attempt);
                log.warn("filings.xbrl.org : trop de requêtes, nouvel essai dans {} s", wait.toSeconds());
                sleep(wait);
            }
        }
    }

    private void waitForSlot() {
        long elapsed = System.nanoTime() - lastRequestAt;
        long remaining = minInterval.toNanos() - elapsed;
        if (lastRequestAt != 0 && remaining > 0) {
            sleep(Duration.ofNanos(remaining));
        }
        lastRequestAt = System.nanoTime();
    }

    private static void sleep(Duration d) {
        if (d.isZero() || d.isNegative()) {
            return;
        }
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrompu pendant l'attente", e);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IndexResponse(List<IndexItem> data) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record IndexItem(FilingInfo attributes) {
    }

    /** Structure xBRL-JSON (seule la partie "facts" nous intéresse). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record XbrlJson(Map<String, XbrlFact> facts) {
    }

    /**
     * Un fait xBRL-JSON. {@code dimensions} contient toujours {@code concept} et {@code period},
     * plus {@code unit} pour un nombre, et éventuellement des axes (ex. {@code ifrs-full:SegmentsAxis}).
     * {@code decimals} vaut un entier ou "INF" : on le garde en Object.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record XbrlFact(String value, Object decimals, Map<String, String> dimensions) {
    }
}
