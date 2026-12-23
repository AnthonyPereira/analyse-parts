package com.analyseparts;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdminTokenFilterTest {

    private static MockHttpServletResponse call(AdminTokenFilter filter, String uri, String token) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        if (token != null) {
            request.addHeader(AdminTokenFilter.HEADER, token);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private static AdminTokenFilter filter(String token) {
        return new AdminTokenFilter(token, new MockEnvironment());
    }

    @Test
    void withATokenAdminRoutesNeedIt() throws Exception {
        AdminTokenFilter filter = filter("s3cret");
        assertThat(call(filter, "/api/admin/ingestion/prices", null).getStatus()).isEqualTo(401);
        assertThat(call(filter, "/api/admin/ingestion/prices", "wrong").getStatus()).isEqualTo(401);
        assertThat(call(filter, "/api/admin/ingestion/prices", "s3cret").getStatus()).isEqualTo(200);
        // le reste du site est public
        assertThat(call(filter, "/api/scores", null).getStatus()).isEqualTo(200);
        assertThat(call(filter, "/societe/FR0000121014", null).getStatus()).isEqualTo(200);
    }

    @Test
    void withoutATokenLocalCallsWithHeaderPass() throws Exception {
        // MockHttpServletRequest a pour serveur « localhost » : appel local
        assertThat(call(filter(""), "/api/admin/ingestion/prices", "local").getStatus()).isEqualTo(200);
    }

    /** Sans jeton, une route admin est refusée sans l'en-tête ou depuis une machine distante. */
    @Test
    void withoutATokenForeignOrHeaderlessCallsAreRefused() throws Exception {
        assertThat(call(filter(""), "/api/admin/ingestion/prices", null).getStatus()).isEqualTo(401);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/admin/ingestion/prices");
        request.setServerName("analyse-parts.fr");
        request.addHeader(AdminTokenFilter.HEADER, "local");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("").doFilter(request, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(401);
    }

    /** Avec le profil prod, le jeton doit faire au moins 32 caractères. */
    @Test
    void prodProfileRequiresALongToken() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new AdminTokenFilter("court", prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ADMIN_TOKEN doit faire au moins 32 caractères");
        assertThat(new AdminTokenFilter("a".repeat(32), prod)).isNotNull();
        // le message ne doit jamais contenir le jeton
        assertThatThrownBy(() -> new AdminTokenFilter("jeton-trop-court-mais-déjà-long", prod))
                .hasMessageNotContaining("jeton");
    }

    /** Les adresses de la revue du 11 novembre 2026 : elles atteignaient le contrôleur sans jeton. */
    @Test
    void disguisedAdminAddressesAreRefused() throws Exception {
        AdminTokenFilter filter = filter("s3cret");
        assertThat(call(filter, "/api/admin/ingestion/esef", null).getStatus()).isEqualTo(401);
        assertThat(call(filter, "/api/%61dmin/ingestion/esef", null).getStatus()).isNotEqualTo(200);
        assertThat(call(filter, "/api/admin;x=1/ingestion/esef", null).getStatus()).isNotEqualTo(200);
        assertThat(call(filter, "/api;x=1/admin/ingestion/esef", null).getStatus()).isNotEqualTo(200);
        assertThat(call(filter, "//api//admin/ingestion/esef", null).getStatus()).isEqualTo(401);
        // même avec le bon jeton, une adresse déguisée est refusée
        assertThat(call(filter, "/api/%61dmin/ingestion/esef", "s3cret").getStatus()).isEqualTo(400);
    }
}
