package dev.blackmarlin.processor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * gRPC services (ADR 0037): reads the method descriptors protoc's grpc-java plugin generates
 * ({@code GreeterGrpc}), checks each {@code @GrpcService} class against them, and describes the
 * rpcs for the wiring and the metadata.
 */
final class GrpcServices {

    static final String SERVICE = "dev.blackmarlin.grpc.GrpcService";
    static final String REPLIES = "dev.blackmarlin.grpc.Replies";
    static final String REQUESTS = "dev.blackmarlin.grpc.Requests";
    static final String CONTEXT = "dev.blackmarlin.grpc.GrpcContext";
    static final String CLIENT = "dev.blackmarlin.grpc.GrpcClient";
    static final String CHANNEL = "dev.blackmarlin.grpc.GrpcChannel";
    private static final String RPC_METHOD = "io.grpc.stub.annotations.RpcMethod";

    enum Kind {
        UNARY("unary"), SERVER_STREAMING("serverStreaming"), CLIENT_STREAMING("clientStreaming"), BIDI_STREAMING("bidiStreaming");

        final String factory;

        Kind(String factory) {
            this.factory = factory;
        }

        boolean streamsIn() {
            return this == CLIENT_STREAMING || this == BIDI_STREAMING;
        }

        boolean streamsOut() {
            return this == SERVER_STREAMING || this == BIDI_STREAMING;
        }
    }

    /** One rpc from the descriptors, and the method that serves it. */
    record Rpc(String name, String fullName, Kind kind, TypeMirror request, TypeMirror response, String accessor,
               ExecutableElement method, boolean takesContext) {
    }

    /** A checked service class. */
    record Service(TypeElement type, TypeElement grpcClass, String serviceName, List<Rpc> rpcs) {
    }

    private final ProcessingEnvironment env;

    GrpcServices(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean isService(Element element) {
        return ScheduledJobs.annotation(element, SERVICE) != null;
    }

    /** Checks a {@code @GrpcService} class; null after reporting what's wrong. */
    Service check(TypeElement type, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        AnnotationMirror annotation = ScheduledJobs.annotation(type, SERVICE);
        TypeElement grpc = classValue(annotation);
        if (grpc == null) {
            fail.accept(type, "@GrpcService on " + simple + " needs the class protoc generated for the service, such as"
                + " @GrpcService(GreeterGrpc.class).");
            return null;
        }
        if (type.getKind() != ElementKind.CLASS || type.getModifiers().contains(Modifier.ABSTRACT)) {
            fail.accept(type, "@GrpcService goes on a class that serves the rpcs. Make " + simple + " a concrete class.");
            return null;
        }
        String serviceName = serviceName(grpc);
        List<Descriptor> descriptors = descriptors(grpc);
        if (serviceName == null || descriptors.isEmpty()) {
            fail.accept(type, grpc.getSimpleName() + " in @GrpcService on " + simple + " isn't a class protoc's grpc-java plugin"
                + " generated: it has no SERVICE_NAME and no @RpcMethod descriptors. Name the <Service>Grpc class generated from"
                + " your .proto file (marlin add grpc sets up the plugin), such as GreeterGrpc.");
            return null;
        }
        Map<String, ExecutableElement> methods = new LinkedHashMap<>();
        for (Element member : type.getEnclosedElements()) {
            if (member instanceof ExecutableElement m && member.getKind() == ElementKind.METHOD
                && m.getModifiers().contains(Modifier.PUBLIC) && !m.getModifiers().contains(Modifier.STATIC)) {
                ExecutableElement other = methods.putIfAbsent(m.getSimpleName().toString(), m);
                if (other != null) {
                    fail.accept(m, simple + " has two public methods named " + m.getSimpleName() + ". An rpc has one method;"
                        + " rename or make the other private.");
                    return null;
                }
            }
        }
        boolean ok = true;
        List<Rpc> rpcs = new ArrayList<>();
        for (Descriptor d : descriptors) {
            String javaName = javaName(d.name());
            ExecutableElement method = methods.remove(javaName);
            if (method == null) {
                fail.accept(type, simple + " doesn't serve rpc " + d.name() + " of " + serviceName + ". Add `public "
                    + signature(d, javaName) + "`.");
                ok = false;
                continue;
            }
            Boolean context = shape(method, d, simple, javaName, fail);
            if (context == null) {
                ok = false;
                continue;
            }
            rpcs.add(new Rpc(d.name(), serviceName + "/" + d.name(), d.kind(), d.request(), d.response(), d.accessor(), method,
                context));
        }
        for (ExecutableElement extra : methods.values()) {
            fail.accept(extra, simple + "." + extra.getSimpleName() + " is public but isn't an rpc of " + serviceName
                + " (its rpcs: " + String.join(", ", descriptors.stream().map(Descriptor::name).toList()) + "). Make it private,"
                + " or add the rpc to the .proto file.");
            ok = false;
        }
        return ok ? new Service(type, grpc, serviceName, rpcs) : null;
    }

    /**
     * Whether the method fits the rpc: true or false for whether it takes a GrpcContext, null
     * after reporting the mismatch.
     */
    private Boolean shape(ExecutableElement method, Descriptor d, String owner, String javaName, BiConsumer<Element, String> fail) {
        var types = env.getTypeUtils();
        List<? extends VariableElement> params = method.getParameters();
        int expected = switch (d.kind()) {
            case UNARY, CLIENT_STREAMING -> 1;
            case SERVER_STREAMING, BIDI_STREAMING -> 2;
        };
        boolean context = params.size() == expected + 1 && erasure(params.get(expected).asType()).equals(CONTEXT);
        boolean fits = params.size() == expected || context;
        if (fits) {
            TypeMirror first = params.getFirst().asType();
            fits = d.kind().streamsIn() ? isOf(first, REQUESTS, d.request()) : types.isSameType(first, d.request());
        }
        if (fits && d.kind().streamsOut()) {
            fits = isOf(params.get(1).asType(), REPLIES, d.response());
        }
        if (fits) {
            TypeMirror returns = method.getReturnType();
            fits = d.kind().streamsOut() ? returns.getKind() == TypeKind.VOID : types.isSameType(returns, d.response());
        }
        if (!fits) {
            fail.accept(method, owner + "." + method.getSimpleName() + " doesn't fit rpc " + d.name() + ", which is "
                + words(d.kind()) + ". Write it as `public " + signature(d, javaName) + "`, with an optional GrpcContext last.");
            return null;
        }
        return context;
    }

    private boolean isOf(TypeMirror type, String wrapper, TypeMirror message) {
        if (!(type instanceof DeclaredType declared) || !erasure(type).equals(wrapper) || declared.getTypeArguments().size() != 1) {
            return false;
        }
        return env.getTypeUtils().isSameType(declared.getTypeArguments().getFirst(), message);
    }

    private static String words(Kind kind) {
        return switch (kind) {
            case UNARY -> "unary (one request, one reply)";
            case SERVER_STREAMING -> "server streaming (one request, a stream of replies)";
            case CLIENT_STREAMING -> "client streaming (a stream of requests, one reply)";
            case BIDI_STREAMING -> "streaming both ways";
        };
    }

    /** The method to write for an rpc, such as {@code HelloReply sayHello(HelloRequest request)}. */
    static String signature(Descriptor d, String javaName) {
        String req = simpleName(d.request());
        String res = simpleName(d.response());
        return switch (d.kind()) {
            case UNARY -> res + " " + javaName + "(" + req + " request)";
            case SERVER_STREAMING -> "void " + javaName + "(" + req + " request, Replies<" + res + "> replies)";
            case CLIENT_STREAMING -> res + " " + javaName + "(Requests<" + req + "> requests)";
            case BIDI_STREAMING -> "void " + javaName + "(Requests<" + req + "> requests, Replies<" + res + "> replies)";
        };
    }

    /** grpc-java's Java name for an rpc: {@code SayHello} → {@code sayHello}, {@code list_orders} → {@code listOrders}. */
    static String javaName(String rpc) {
        StringBuilder out = new StringBuilder();
        boolean upper = false;
        for (char c : rpc.toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                out.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        if (!out.isEmpty()) {
            out.setCharAt(0, Character.toLowerCase(out.charAt(0)));
        }
        return out.toString();
    }

    /** An rpc as the generated class declares it. */
    record Descriptor(String name, Kind kind, TypeMirror request, TypeMirror response, String accessor) {
    }

    /** The {@code @RpcMethod} descriptors of a generated {@code <Service>Grpc} class, in declaration order. */
    private List<Descriptor> descriptors(TypeElement grpc) {
        List<Descriptor> out = new ArrayList<>();
        for (Element member : grpc.getEnclosedElements()) {
            if (!(member instanceof ExecutableElement m)) {
                continue;
            }
            AnnotationMirror rpc = ScheduledJobs.annotation(m, RPC_METHOD);
            if (rpc == null) {
                continue;
            }
            String full = null;
            TypeMirror request = null;
            TypeMirror response = null;
            Kind kind = null;
            for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e : rpc.getElementValues().entrySet()) {
                Object value = e.getValue().getValue();
                switch (e.getKey().getSimpleName().toString()) {
                    case "fullMethodName" -> full = String.valueOf(value);
                    case "requestType" -> request = value instanceof TypeMirror t ? t : null;
                    case "responseType" -> response = value instanceof TypeMirror t ? t : null;
                    case "methodType" -> kind = value instanceof VariableElement v ? kind(v.getSimpleName().toString()) : null;
                    default -> {
                    }
                }
            }
            if (full == null || request == null || response == null || kind == null) {
                continue;
            }
            out.add(new Descriptor(full.substring(full.lastIndexOf('/') + 1), kind, request, response, m.getSimpleName().toString()));
        }
        return out;
    }

    private static Kind kind(String methodType) {
        return switch (methodType) {
            case "UNARY" -> Kind.UNARY;
            case "SERVER_STREAMING" -> Kind.SERVER_STREAMING;
            case "CLIENT_STREAMING" -> Kind.CLIENT_STREAMING;
            case "BIDI_STREAMING" -> Kind.BIDI_STREAMING;
            default -> null;
        };
    }

    /**
     * The gRPC service a stub calls, such as {@code shop.Billing} for a
     * {@code BillingGrpc.BillingBlockingStub}: the {@code SERVICE_NAME} of the class it's nested in,
     * or null for any other type.
     */
    static String serviceOfStub(TypeMirror stub) {
        if (stub instanceof DeclaredType declared && declared.asElement().getEnclosingElement() instanceof TypeElement outer) {
            return serviceName(outer);
        }
        return null;
    }

    /** The {@code SERVICE_NAME} constant, such as {@code shop.Greeter}. */
    private static String serviceName(TypeElement grpc) {
        for (Element member : grpc.getEnclosedElements()) {
            if (member instanceof VariableElement field && field.getSimpleName().contentEquals("SERVICE_NAME")
                && field.getConstantValue() instanceof String name) {
                return name;
            }
        }
        return null;
    }

    private static TypeElement classValue(AnnotationMirror annotation) {
        if (annotation == null) {
            return null;
        }
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e : annotation.getElementValues().entrySet()) {
            if (e.getKey().getSimpleName().contentEquals("value") && e.getValue().getValue() instanceof DeclaredType t
                && t.asElement() instanceof TypeElement element) {
                return element;
            }
        }
        return null;
    }

    private String erasure(TypeMirror type) {
        return env.getTypeUtils().erasure(type).toString();
    }

    static String simpleName(TypeMirror type) {
        String name = type.toString();
        int generic = name.indexOf('<');
        String base = generic < 0 ? name : name.substring(0, generic);
        return base.substring(base.lastIndexOf('.') + 1);
    }
}
