package com.analyseparts.analysis.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.analyseparts.analysis.model.ReportAnalysis.Point;
import com.analyseparts.analysis.model.ReportAnalysis.Theme;
import com.analyseparts.financials.model.FilingRef;
import com.analyseparts.ingestion.esef.client.AmfFilingsClient;
import com.analyseparts.ingestion.esef.client.EsefReportDocuments;
import com.analyseparts.ingestion.esef.client.FilingsXbrlClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Banc d'essai des modèles de chat : lequel lit le mieux un rapport annuel ?
 * <p>
 * Méthode : pour chaque rapport, on extrait les passages et on construit l'index une seule fois
 * (les embeddings, par Ollama, sont la partie lente) ; puis chaque modèle exécute la lecture de
 * production ({@code ReportAnalyst.analyse}, relecture des thèmes {@code BUSINESS,ADVANTAGES}) sur
 * le même index. On relève la durée, le nombre de points par thème, les points écartés, les lots
 * dont la réponse JSON était illisible (avertissements « illisible » du journal) et les erreurs.
 * <p>
 * Pour un jugement ultérieur (humain ou modèle), le banc écrit aussi les passages que la lecture
 * reçoit pour les risques, l'activité et les avantages ({@code <isin>-*-passages.md}).
 * <p>
 * Lancement (PowerShell, Ollama allumé, clé de l'API Neogen) :
 * <pre>
 * $env:MODEL_BENCHMARK='1'; $env:NEOGEN_API_KEY='...'; ./mvnw test -Dtest=ModelBenchmarkTest
 * </pre>
 * Variables facultatives : {@code NEOGEN_URL} (par défaut {@code https://neogen.neosoft.fr/api}) et
 * {@code MODEL_BENCHMARK_MODELS} (liste de modèles séparés par des virgules). Tout est écrit dans
 * {@code target/model-benchmark/}. Chaque couple (rapport, modèle) est gardé dans
 * {@code <isin>-<modèle>.json} et n'est pas relancé : le banc peut être repris après une
 * interruption ; supprimer le fichier pour refaire un essai. Résumé : {@code resultats.md}.
 */
@EnabledIfEnvironmentVariable(named = "MODEL_BENCHMARK", matches = ".+")
class ModelBenchmarkTest {

    private static final Path DIR = Path.of("target", "model-benchmark");
    private static final Path XHTML_DIR = Path.of("target", "embedding-benchmark");
    private static final LocalDate PERIOD_END = LocalDate.of(2025, 12, 31);
    private static final String DEFAULT_MODELS = "standard,standard-high-qwen-3-8,standard-max-qwen-3-8,swe-high-glm-53-flash";

    private static final List<Report> REPORTS = List.of(
            new Report("FR0000120321", "L'Oréal", "https://fr.ftp.opendatasoft.com/datadila/INFOFI/144/8888/01/FC144619472_20260318.zip"),
            new Report("FR0000120578", "Sanofi", "/549300E9PC51EN656011/2025-12-31/ESEF/FR/0/sny-2025-12-31-2-fr.json"),
            new Report("FR0000120271", "TotalEnergies", "/529900S21EQ1BO4ESM68/2025-12-31/ESEF/FR/0/529900S21EQ1BO4ESM68-2025-12-31-1-fr.json"));

    record Report(String isin, String name, String url) {
    }

    /** Le résultat d'un essai, tel que gardé sur disque ; {@code error} est nul si l'essai a réussi. */
    record Run(List<Theme> themes, int rejected, int illegibleBatches, double seconds, String error) {
    }

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void compareChatModels() throws IOException {
        Files.createDirectories(DIR);
        List<String> models = Arrays.stream(env("MODEL_BENCHMARK_MODELS", DEFAULT_MODELS).split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).toList();

        OpenAiChatModel chat = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl(env("NEOGEN_URL", "https://neogen.neosoft.fr/api"))
                        .apiKey(env("NEOGEN_API_KEY", "absente"))
                        .timeout(Duration.ofMinutes(10)) // les modèles qui raisonnent peuvent être lents
                        .maxRetries(0)
                        .build())
                .build();
        EmbeddingModel embeddings = createEmbeddings();

        // rapport -> modèle -> essai
        Map<Report, Map<String, Run>> runs = new LinkedHashMap<>();
        for (Report report : REPORTS) {
            Map<String, Run> byModel = new LinkedHashMap<>();
            runs.put(report, byModel);
            PassageSearch.Index index = null; // construit seulement si un essai reste à faire
            for (String model : models) {
                Path cache = DIR.resolve(report.isin() + "-" + model + ".json");
                if (Files.exists(cache)) {
                    byModel.put(model, json.readValue(Files.readString(cache), Run.class));
                    System.out.printf("%s / %s : déjà fait%n", report.name(), model);
                    continue;
                }
                if (index == null) {
                    index = buildIndex(report, embeddings);
                }
                Run run = run(chat, model, report, index);
                Files.writeString(cache, json.writerWithDefaultPrettyPrinter().writeValueAsString(run));
                byModel.put(model, run);
                System.out.printf("%s / %s : %.0f s%s%n", report.name(), model, run.seconds(),
                        run.error() == null ? "" : " (erreur : " + run.error() + ")");
            }
        }
        String summary = buildSummary(runs);
        Files.writeString(DIR.resolve("resultats.md"), summary);
        System.out.println(summary);
    }

    private Run run(OpenAiChatModel chat, String model, Report report, PassageSearch.Index index) {
        ReportAnalyst analyst = new ReportAnalyst(chat, json, model, "BUSINESS,ADVANTAGES", maxTokens(model));
        Logger logger = (Logger) LoggerFactory.getLogger(ReportAnalyst.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        long start = System.nanoTime();
        try {
            ReportAnalyst.Result result = analyst.analyse(report.name(), PERIOD_END, index);
            return new Run(result.themes(), result.rejected(), countIllegible(appender), seconds(start), null);
        } catch (RuntimeException e) {
            return new Run(List.of(), 0, countIllegible(appender), seconds(start), String.valueOf(e));
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static double seconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1e9;
    }

    private static int countIllegible(ListAppender<ILoggingEvent> appender) {
        return (int) appender.list.stream()
                .filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN) && e.getFormattedMessage().contains("illisible"))
                .count();
    }

    /** Extrait les passages, construit l'index et écrit les passages des trois thèmes pour le jugement. */
    private PassageSearch.Index buildIndex(Report report, EmbeddingModel embeddings) throws IOException {
        List<String> passages = ReportText.extractPassages(new ByteArrayInputStream(downloadXhtml(report)));
        PassageSearch.Index index = new PassageSearch(
                new EmbeddingBenchmarkTest.CachingEmbeddings(embeddings).withQueryPrefix("query: ")).buildIndex(passages);
        System.out.printf("%s : %d passages indexés%n", report.name(), passages.size());
        writePassages(report, index, ReportAnalyst.Topic.RISKS, "risques");
        writePassages(report, index, ReportAnalyst.Topic.BUSINESS, "activite");
        writePassages(report, index, ReportAnalyst.Topic.ADVANTAGES, "avantages");
        return index;
    }

    private static void writePassages(Report report, PassageSearch.Index index, ReportAnalyst.Topic topic, String name)
            throws IOException {
        StringBuilder out = new StringBuilder("# ").append(report.name()).append(" : ").append(topic.title)
                .append("\n\n").append(topic.question).append("\n\n");
        int n = 1;
        for (int i : topic.selectPassages(index)) {
            out.append("## Passage ").append(n++).append(" (n° ").append(i).append(")\n\n")
                    .append(index.getPassage(i)).append("\n\n");
        }
        Files.writeString(DIR.resolve(report.isin() + "-" + name + "-passages.md"), out.toString());
    }

    private static String buildSummary(Map<Report, Map<String, Run>> runs) {
        StringBuilder out = new StringBuilder("## Modèles de chat : lecture des rapports annuels\n\n")
                .append("| Rapport | Modèle | Durée (s) | Points activité / avantages / risques | Écartés | Lots illisibles | Erreur |\n")
                .append("|---|---|---|---|---|---|---|\n");
        runs.forEach((report, byModel) -> byModel.forEach((model, run) -> out.append(String.format(
                "| %s | %s | %.0f | %d / %d / %d | %d | %d | %s |%n", report.name(), model, run.seconds(),
                count(run, "BUSINESS"), count(run, "ADVANTAGES"), count(run, "RISKS"),
                run.rejected(), run.illegibleBatches(),
                run.error() == null ? "" : run.error().replace('\n', ' ').replace("|", "/")))));
        runs.forEach((report, byModel) -> {
            out.append("\n## ").append(report.name()).append("\n");
            byModel.forEach((model, run) -> {
                out.append("\n### ").append(model).append("\n");
                if (run.error() != null) {
                    out.append("\nErreur : ").append(run.error()).append("\n");
                }
                for (Theme theme : run.themes()) {
                    out.append("\n**").append(theme.key()).append(" : ").append(theme.title()).append("**\n\n");
                    int n = 1;
                    for (Point p : theme.points()) {
                        out.append(n++).append(". ").append(p.title()).append(" — ").append(p.explanation())
                                .append(" — « ").append(p.quote()).append(" »\n");
                    }
                }
            });
        });
        return out.toString();
    }

    private static int count(Run run, String key) {
        return run.themes().stream().filter(t -> t.key().equals(key)).mapToInt(t -> t.points().size()).sum();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private byte[] downloadXhtml(Report report) throws IOException {
        Files.createDirectories(XHTML_DIR);
        Path cached = XHTML_DIR.resolve(report.isin() + ".xhtml");
        if (Files.exists(cached)) {
            return Files.readAllBytes(cached);
        }
        var documents = new EsefReportDocuments(
                new AmfFilingsClient(RestClient.builder(), "https://www.info-financiere.gouv.fr"),
                new FilingsXbrlClient(RestClient.builder(), "https://filings.xbrl.org", Duration.ofSeconds(2),
                        List.of(Duration.ofSeconds(30), Duration.ofSeconds(60))));
        byte[] xhtml = documents.downloadXhtml(new FilingRef(report.isin(), PERIOD_END, report.url()));
        Files.write(cached, xhtml);
        return xhtml;
    }

    /** Délai long : le premier appel charge le modèle en mémoire graphique. */
    private static EmbeddingModel createEmbeddings() {
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory();
        factory.setReadTimeout(Duration.ofMinutes(5));
        OllamaApi ollama = OllamaApi.builder()
                .restClientBuilder(RestClient.builder().requestFactory(factory))
                .build();
        return OllamaEmbeddingModel.builder()
                .ollamaApi(ollama)
                .options(OllamaEmbeddingOptions.builder().model("snowflake-arctic-embed2").build())
                .build();
    }

    /** Un modèle qui réfléchit compte sa réflexion dans la limite : 2 500 tokens ne lui laissent rien pour répondre. */
    private static int maxTokens(String model) {
        String env = System.getenv("MODEL_BENCHMARK_MAX_TOKENS");
        if (env != null && !env.isBlank()) {
            return Integer.parseInt(env.strip());
        }
        return model.equals("standard") ? ReportAnalyst.MAX_ANSWER_TOKENS : 16000;
    }
}
