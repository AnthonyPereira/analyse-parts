package com.analyseparts.ingestion.esef.client;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.Arrays;
import java.util.Locale;

/**
 * Refuse les téléchargements hors du périmètre autorisé : une URL absolue doit être en
 * {@code https} et viser un hôte de la liste blanche (l'hôte de l'URL de base du client est
 * toujours accepté). Les URL relatives sont servies par le client lui-même : elles passent.
 */
final class DownloadGuard {

    private final String allowedHosts;
    private final String baseHost;

    DownloadGuard(String allowedHosts, String baseUrl) {
        this.allowedHosts = allowedHosts;
        this.baseHost = host(baseUrl);
    }

    /** Sans suivi des redirections : seule l'adresse contrôlée est appelée. */
    static ClientHttpRequestFactory noRedirects() {
        return new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build());
    }

    static void refuseRedirect(HttpStatusCode status) {
        if (status.is3xxRedirection()) {
            throw new RestClientException("Redirection refusée (" + status.value() + ")");
        }
    }

    /** Lève {@link RestClientException} si l'adresse ne doit pas être téléchargée. */
    void check(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            // espace ou caractère non encodé : toléré dans un chemin relatif seulement
            if (url.startsWith("//") || url.matches("(?i)^[a-z][a-z0-9+.-]*:.*")) {
                throw new RestClientException("Adresse de téléchargement refusée : adresse illisible");
            }
            return;
        }
        if (!uri.isAbsolute() && uri.getRawAuthority() == null) {
            return; // résolue contre l'URL de base du client
        }
        String host = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !isAllowed(host)) {
            throw new RestClientException("Adresse de téléchargement refusée : " + host);
        }
    }

    private boolean isAllowed(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals(baseHost) || Arrays.stream(allowedHosts.split(","))
                .map(String::strip)
                .anyMatch(a -> a.toLowerCase(Locale.ROOT).equals(h));
    }

    private static String host(String url) {
        URI uri = URI.create(url);
        return uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
    }
}
