package com.analyseparts.analysis.service;

import com.analyseparts.analysis.model.AnalysisView;
import com.analyseparts.analysis.model.ReportAnalysis;
import com.analyseparts.analysis.model.AnalysisView.State;
import com.analyseparts.analysis.persistence.AnalysisRepository;
import com.analyseparts.analysis.service.ReportAnalysisRunner;
import com.analyseparts.analysis.service.ReportAnalyst;
import com.analyseparts.company.model.Company;
import com.analyseparts.company.persistence.CompanyRepository;
import com.analyseparts.financials.model.FilingRef;
import com.analyseparts.financials.FinancialsService;
import com.analyseparts.financials.model.CompanySize;
import com.analyseparts.market.MarketDataService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * La file d'attente des lectures de rapports.
 * <p>
 * Une lecture occupe la carte graphique plusieurs minutes : elles passent <b>une par une</b>, dans un
 * seul fil d'exécution. Demander deux fois la même société ne la met pas deux fois dans la file.
 * L'état « en attente / en cours / échec » est gardé en mémoire (perdu au redémarrage, sans gravité) ;
 * les lectures réussies sont en base.
 */
@Service
public class AnalysisService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisService.class);

    private final CompanyRepository companies;
    private final FinancialsService financials;
    private final AnalysisRepository repository;
    private final ReportAnalysisRunner runner;
    private final ReportAnalyst analyst;
    private final Clock clock = Clock.systemUTC();

    private final ExecutorService queue = Executors.newSingleThreadExecutor(r -> new Thread(r, "report-analysis"));
    private final Map<Long, State> pending = new ConcurrentHashMap<>();
    private final Map<Long, String> errors = new ConcurrentHashMap<>();
    private final List<Unsaved> buffer = new ArrayList<>();
    private final int saveBatch;

    private final MarketDataService market;

    public AnalysisService(CompanyRepository companies, FinancialsService financials, AnalysisRepository repository,
                           ReportAnalysisRunner runner, ReportAnalyst analyst,
                           MarketDataService market,
                           @Value("${analyse-parts.analysis.save-batch:1}") int saveBatch) {
        this.companies = companies;
        this.financials = financials;
        this.repository = repository;
        this.runner = runner;
        this.analyst = analyst;
        this.market = market;
        this.saveBatch = saveBatch;
    }

    /** Où en est la lecture du rapport d'une société ; vide si la société est inconnue. */
    public Optional<AnalysisView> findView(String isin) {
        return companies.findByIsin(isin).map(c -> findView(c.getId()));
    }

    private AnalysisView findView(long companyId) {
        Optional<ReportAnalysis> last = repository.findLatest(companyId);
        State state = pending.getOrDefault(companyId,
                errors.containsKey(companyId) ? State.FAILED : last.isPresent() ? State.DONE : State.NONE);
        return new AnalysisView(state, errors.get(companyId), last.orElse(null));
    }

    /** Met la lecture du dernier rapport d'une société dans la file ; vide si la société est inconnue. */
    public Optional<AnalysisView> request(String isin) {
        return companies.findByIsin(isin).map(c -> {
            enqueue(c);
            return findView(c.getId());
        });
    }

    /**
     * Met dans la file chaque société dont le dernier rapport n'a pas encore été lu (une requête
     * pour tous les derniers rapports). Une société en échec depuis le démarrage n'est pas reprise,
     * sinon le lecteur local la relancerait à chaque tour ; une demande explicite ({@link #request})
     * la relance. Les plus grosses sociétés passent d'abord (chiffre d'affaires en euros, ou total du
     * bilan) : avec plus d'un millier de rapports à lire, la démo a vite ceux des sociétés connues.
     */
    public int requestMissing() {
        Set<String> done = new HashSet<>(repository.findAnalysedSourceIds());
        synchronized (buffer) {
            buffer.forEach(b -> done.add(b.analysis().sourceId()));
        }
        Map<Long, FilingRef> latest = financials.findLatestFilings();
        int queued = 0;
        for (Company company : bySizeDescending(companies.findAll())) {
            FilingRef filing = latest.get(company.getId());
            if (filing != null && !done.contains(filing.sourceId()) && !errors.containsKey(company.getId())
                    && enqueue(company)) {
                queued++;
            }
        }
        log.info("{} rapports mis dans la file de lecture", queued);
        return queued;
    }

    private List<Company> bySizeDescending(List<Company> all) {
        Map<Long, CompanySize> sizes = financials.findLatestSizes();
        Map<String, Double> eurPerUnit = new HashMap<>();
        Map<Long, Double> eur = new HashMap<>();
        sizes.forEach((id, s) -> eur.put(id, s.amount().doubleValue() * eurPerUnit.computeIfAbsent(s.currency(),
                c -> market.convert(BigDecimal.ONE, c, "EUR").map(BigDecimal::doubleValue).orElse(0.0))));
        return all.stream()
                .sorted(Comparator.comparingDouble((Company c) -> eur.getOrDefault(c.getId(), 0.0)).reversed())
                .toList();
    }

    /** Vrai quand aucune lecture n'est en attente ni en cours. */
    public boolean isIdle() {
        return pending.isEmpty();
    }

    /**
     * Classe par importance les points des lectures faites avant le classement (ADR 0018), sans
     * relire les rapports : un appel au modèle par thème, quelques secondes par société. Passe par
     * la même file que les lectures, pour ne jamais occuper la carte graphique deux fois.
     */
    public int requestRanking() {
        var ids = repository.findCompaniesWithUnrankedAnalysis();
        ids.forEach(id -> queue.submit(() -> rank(id)));
        log.info("{} lectures mises dans la file de classement", ids.size());
        return ids.size();
    }

    private void rank(long companyId) {
        try {
            Company company = companies.findById(companyId).orElseThrow();
            repository.findLatest(companyId).filter(a -> a.rankedAt() == null).ifPresent(a -> {
                var ranked = a.withRankedThemes(analyst.rankThemes(company.getName(), a.themes()), clock.instant());
                repository.save(companyId, ranked);
                log.info("Points de {} classés par importance", company.getName());
            });
        } catch (RuntimeException e) {
            log.warn("Classement de la lecture {} en échec : {}", companyId, e.getMessage());
        }
    }

    /** Un nouveau rapport : on le lit s'il est le plus récent de la société (pas un exercice passé). */
    public void handleNewFiling(long companyId, String sourceId) {
        boolean latest = financials.findLatestFiling(companyId).map(f -> f.sourceId().equals(sourceId)).orElse(false);
        if (latest) {
            companies.findById(companyId).ifPresent(this::enqueue);
        }
    }

    private boolean enqueue(Company company) {
        long id = company.getId();
        if (pending.putIfAbsent(id, State.QUEUED) != null) {
            return false; // déjà dans la file
        }
        queue.submit(() -> run(company));
        return true;
    }

    private void run(Company company) {
        long id = company.getId();
        pending.put(id, State.RUNNING);
        try {
            FilingRef filing = financials.findLatestFiling(id)
                    .orElseThrow(() -> new IllegalStateException("Aucun rapport annuel enregistré"));
            ReportAnalysis analysis = runner.run(company.getName(), filing);
            save(id, analysis);
            errors.remove(id);
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            // message public fixe : le détail (adresses, base, API) reste dans les journaux
            errors.put(id, "Lecture en échec : réessayez plus tard");
            // pile complète : une erreur sans message (ArrayIndexOutOfBoundsException) ne dit pas où chercher
            log.warn("Lecture du rapport de {} en échec : {}", company.getName(), message, e);
        } finally {
            pending.remove(id);
        }
    }

    /**
     * Enregistre une lecture. Avec {@code analyse-parts.analysis.save-batch} supérieur à 1 (lecteur
     * local, ADR 0019), les lectures attendent en mémoire et sont écrites par paquets : la base en
     * ligne peut s'endormir entre deux écritures. Le dernier paquet est écrit quand la file se vide
     * ou à l'arrêt ; un arrêt brutal le perd, et ces rapports seront relus.
     */
    private void save(long companyId, ReportAnalysis analysis) {
        if (saveBatch <= 1) {
            repository.save(companyId, analysis);
            return;
        }
        synchronized (buffer) {
            buffer.add(new Unsaved(companyId, analysis));
            if (buffer.size() >= saveBatch || pending.size() <= 1) {
                flush();
            }
        }
    }

    private record Unsaved(long companyId, ReportAnalysis analysis) {
    }

    private void flush() {
        synchronized (buffer) {
            if (buffer.isEmpty()) {
                return;
            }
            buffer.forEach(b -> repository.save(b.companyId(), b.analysis()));
            log.info("{} lectures enregistrées", buffer.size());
            buffer.clear();
        }
    }

    @PreDestroy
    void stop() {
        queue.shutdownNow();
        flush();
    }

}
