package {{pkg}};

import {{protoPkg}}.proto.HelloReply;
import {{protoPkg}}.proto.HelloRequest;
import {{protoPkg}}.proto.{{Name}}Grpc;
import dev.blackmarlin.grpc.GrpcService;

/**
 * Serves the {{Name}} gRPC service from {{proto}}: one public method per rpc, which the build
 * checks against the .proto file. A server-streaming rpc takes Replies to send to, a
 * client-streaming one reads Requests, and any method may take a GrpcContext last for the
 * metadata, deadline and caller. Throw GrpcException, or the usual HTTP exceptions, to fail a call.
 */
// Who may call these rpcs: @Public, @Authenticated, @Roles(...) or @Permission(...).
{{access}}
@GrpcService({{Name}}Grpc.class)
public class {{Name}}GrpcService {

    public HelloReply hello(HelloRequest request) {
        return HelloReply.newBuilder().setMessage("Hello, " + request.getName()).build();
    }
}
