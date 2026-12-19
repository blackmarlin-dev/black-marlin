package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import {{protoPkg}}.proto.HelloRequest;
import {{protoPkg}}.proto.{{Name}}Grpc;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestApp;
{{testUserImport}}import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class {{Name}}GrpcServiceTest {

    @Test
    void answersHello(TestApp app) {
        var stub = {{stub}};
        var reply = stub.hello(HelloRequest.newBuilder().setName("Ada").build());
        assertEquals("Hello, Ada", reply.getMessage());
    }
}
