package com.sanctions.screening.recall;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.core5.http.HttpHost;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides a default {@link OpenSearchClient} bean for {@link OpenSearchRecallClient}
 * when the host application does not define one explicitly.
 */
@Configuration
public class ScreeningOpenSearchConfiguration {

    @Bean
    @ConditionalOnMissingBean(OpenSearchTransport.class)
    public OpenSearchTransport screeningOpenSearchTransport(
            ObjectMapper objectMapper,
            @Value("${sanctions.opensearch.uri:http://localhost:9200}") String endpointUri,
            @Value("${sanctions.opensearch.username:}") String username,
            @Value("${sanctions.opensearch.password:}") String password
    ) {
        URI uri = URI.create(endpointUri);
        String scheme = uri.getScheme() == null ? "http" : uri.getScheme();
        String host = uri.getHost() == null ? "localhost" : uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(scheme) ? 443 : 9200);
        HttpHost httpHost = new HttpHost(scheme, host, port);

        ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder.builder(httpHost)
                .setMapper(new JacksonJsonpMapper(objectMapper));

        if (username != null && !username.isBlank()) {
            BasicCredentialsProvider credentialsProvider = new BasicCredentialsProvider();
            credentialsProvider.setCredentials(
                    new AuthScope(httpHost),
                    new UsernamePasswordCredentials(username, password == null ? new char[0] : password.toCharArray())
            );
            builder.setHttpClientConfigCallback(httpClientBuilder ->
                    httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider));
        }

        return builder.build();
    }

    @Bean
    @ConditionalOnMissingBean(OpenSearchClient.class)
    public OpenSearchClient screeningOpenSearchClient(OpenSearchTransport transport) {
        return new OpenSearchClient(transport);
    }
}
