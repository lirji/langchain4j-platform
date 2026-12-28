package com.lrj.platform.knowledge.evidence;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.util.Arrays;

/** 证据前缀与原件、准备结果分离。query 只装配 reader 和前缀级只读凭据。 */
public final class S3EvidenceObjects {
    private S3EvidenceObjects() {}

    /** 地址只由不可变身份推导，外部不能指定对象路径或前缀。 */
    public static String prefix(EvidenceArchive.Identity identity) { return prefix(identity.scope()); }

    private static String prefix(String scope) {
        if (!scope.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("invalid evidence scope");
        return "rag/evidence/v1/" + scope + "/";
    }

    private static String key(String scope,EvidenceArchive.Ref ref) {
        return prefix(scope)+ref.hash();
    }

    /** 不提供列桶、原件或任意对象地址的读取入口。 */
    public static EvidenceArchive.Reader reader(S3Client client,String bucket) {
        return (scope,ref) -> {
            var request = GetObjectRequest.builder().bucket(bucket).key(key(scope,ref)).build();
            try (var stream = client.getObject(request)) {
                if (stream.response().contentLength()!=ref.size()) {
                    stream.abort();
                    throw new IOException("EVIDENCE_INTEGRITY");
                }
                byte[] data = stream.readNBytes(ref.size()+1);
                if (data.length != ref.size() || !EvidenceArchive.digest(data).equals(ref.hash()))
                    throw new IOException("EVIDENCE_INTEGRITY");
                return data;
            } catch (SdkException unavailable) {
                throw new IOException("EVIDENCE_UNAVAILABLE",unavailable);
            }
        };
    }

    /** 条件创建防止覆盖，重放碰到已有对象时复核字节。 */
    public static EvidenceArchive.Writer writer(S3Client client,String bucket) {
        return (scope,ref,bytes) -> {
            if (bytes.length != ref.size() || !EvidenceArchive.digest(bytes).equals(ref.hash()))
                throw new IOException("EVIDENCE_INTEGRITY");
            var request = PutObjectRequest.builder().bucket(bucket).key(key(scope,ref))
                    .contentType("application/json").ifNoneMatch("*").build();
            try {
                client.putObject(request,RequestBody.fromBytes(bytes));
            } catch (S3Exception collision) {
                if (collision.statusCode()!=412) throw new IOException("EVIDENCE_WRITE_FAILED",collision);
                if (!Arrays.equals(reader(client,bucket).get(scope,ref),bytes))
                    throw new IOException("EVIDENCE_INTEGRITY");
            } catch (SdkException unavailable) {
                throw new IOException("EVIDENCE_WRITE_FAILED",unavailable);
            }
        };
    }
}
