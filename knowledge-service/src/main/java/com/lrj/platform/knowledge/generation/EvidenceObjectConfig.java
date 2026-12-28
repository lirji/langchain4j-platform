package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.evidence.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import java.net.URI;
import java.time.Duration;

/** 查询端使用独立只读凭据，不装配原件客户端或写入器。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnExpression("${app.rag.v9.enabled:false} && ('${app.rag.runtime.role:combined}' == 'query' || '${app.rag.runtime.role:combined}' == 'combined')")
class EvidenceObjectConfig {
    record ReadClient(S3Client client) implements AutoCloseable {
        @Override public void close() { client.close(); }
    }

    @Bean(destroyMethod="close")
    ReadClient evidenceReadClient(@Value("${app.rag.v9.reader.endpoint}") URI endpoint,
            @Value("${app.rag.v9.reader.region:us-east-1}") String region,
            @Value("${app.rag.v9.reader.access-key}") String key,
            @Value("${app.rag.v9.reader.secret-key}") String secret) {
        return new ReadClient(S3Client.builder().endpointOverride(endpoint).forcePathStyle(true)
                .region(Region.of(region)).overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(3)))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(key,secret))).build());
    }

    @Bean
    EvidenceArchive.Reader evidenceReader(ReadClient reader,@Value("${app.rag.v9.bucket}") String bucket) {
        return S3EvidenceObjects.reader(reader.client(),bucket);
    }
}
