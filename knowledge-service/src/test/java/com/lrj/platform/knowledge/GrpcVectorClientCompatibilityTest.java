package com.lrj.platform.knowledge;

import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.milvus.grpc.GetVersionRequest;
import io.milvus.grpc.GetVersionResponse;
import io.milvus.grpc.MilvusServiceGrpc;
import io.qdrant.client.grpc.Collections;
import io.qdrant.client.grpc.CollectionsGrpc;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 通过实际回环传输验证两套生成桩能共享同一 gRPC 和 Protobuf 运行时。 */
class GrpcVectorClientCompatibilityTest {
    @Test
    void bothVectorClientsCanUseOneTransport() throws Exception {
        var address = new InetSocketAddress("127.0.0.1", 0);
        var server = NettyServerBuilder.forAddress(address)
                .addService(new MilvusServiceGrpc.MilvusServiceImplBase() {
                    @Override
                    public void getVersion(GetVersionRequest request, StreamObserver<GetVersionResponse> reply) {
                        reply.onNext(GetVersionResponse.newBuilder().setVersion("fixture").build());
                        reply.onCompleted();
                    }
                })
                .addService(new CollectionsGrpc.CollectionsImplBase() {
                    @Override
                    public void list(Collections.ListCollectionsRequest request,
                                     StreamObserver<Collections.ListCollectionsResponse> reply) {
                        reply.onNext(Collections.ListCollectionsResponse.newBuilder().setTime(0.5).build());
                        reply.onCompleted();
                    }
                }).build().start();
        try {
            var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            try {
                var milvus = MilvusServiceGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS);
                assertThat(milvus.getVersion(GetVersionRequest.getDefaultInstance()).getVersion()).isEqualTo("fixture");
                var qdrant = CollectionsGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS);
                assertThat(qdrant.list(Collections.ListCollectionsRequest.getDefaultInstance()).getTime()).isEqualTo(0.5);
            } finally {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
