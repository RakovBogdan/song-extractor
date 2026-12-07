package io.github.bohdanrakov.configuration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpRequest;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.util.Map;

@Component
public class ClientCredentialsTokenInterceptor implements ClientHttpRequestInterceptor {

    private final RestClient authServerClient;
    private final String clientId;
    private final String clientSecret;

    public ClientCredentialsTokenInterceptor(RestClient.Builder restClientBuilder,
                                             @Value("${auth.server.token-uri}") String tokenUri,
                                             @Value("${auth.client.id}") String clientId,
                                             @Value("${auth.client.secret}") String clientSecret) {
        this.authServerClient = restClientBuilder.clone().baseUrl(tokenUri).build();
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        request.getHeaders().setBearerAuth(fetchToken());
        return execution.execute(request, body);
    }

    private String fetchToken() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");

        Map<?, ?> response = authServerClient.post()
                .headers(headers -> headers.setBasicAuth(clientId, clientSecret))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(Map.class);

        if (response == null || !(response.get("access_token") instanceof String token) || token.isBlank()) {
            throw new RestClientException("Authorization server response does not contain an access_token");
        }
        return token;
    }
}
