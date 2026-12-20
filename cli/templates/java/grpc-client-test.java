package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{javaPkg}}.{{Service}}Grpc;
{{messageImports}}import dev.blackmarlin.grpc.GrpcChannel;
import dev.blackmarlin.testing.StubGrpc;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

/** The {{key}} client against a stand-in for the {{Service}} service. */
class {{Name}}GrpcClientModuleTest {

    /** Answers {{Rpc}} as the real service would; give it the replies your code needs. */
    static class Fake{{Service}} extends {{Service}}Grpc.{{Service}}ImplBase {

        @Override
        public void {{rpcMethod}}({{Request}} request, StreamObserver<{{Response}}> replies) {
            replies.onNext({{Response}}.getDefaultInstance());
            replies.onCompleted();
        }
    }

    @Test
    void calls{{Rpc}}() {
        try (StubGrpc service = StubGrpc.start(new Fake{{Service}}());
             GrpcChannel channel = GrpcChannel.builder().url(service.url()).build()) {
            var stub = {{Name}}GrpcClientModule.{{method}}(channel);
            stub.{{rpcMethod}}({{Request}}.getDefaultInstance());
            assertEquals("{{fullMethod}}", service.lastCall().method());
        }
    }
}
