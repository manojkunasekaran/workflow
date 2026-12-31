package com.app.persistence.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.persistence.admission.McpCatalogAccessStore;
import com.app.persistence.admission.McpAdmissionStore;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import reactor.core.publisher.Mono;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** QA-only actual SDK transport with strict bounded ingress, not a complete MCP server protocol. */
final class QaScopedMcpServlet extends HttpServlet {
    static final String ENDPOINT="/qa-mcp";
    private static final int MAX=4096;
    private static final String CTX="qa_verified_service";
    private static final ObjectMapper JSON=new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(8)
                    .maxStringLength(128).maxNumberLength(10).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpServletStatelessServerTransport sdk;
    private final McpServicePrincipalVerifier verifier;
    private final McpCatalogAccessStore discovery;
    private final McpAdmissionStore store;

    private record Gate(String token,String idempotency,String method,String tool,String cursor) {
        @Override public String toString(){return "QaMcpGate[redacted]";}
    }

    QaScopedMcpServlet(McpServicePrincipalVerifier verifier,McpCatalogAccessStore discovery,McpAdmissionStore store) {
        this.verifier=verifier; this.discovery=discovery; this.store=store;
        sdk=HttpServletStatelessServerTransport.builder().messageEndpoint(ENDPOINT).maxRequestSize(MAX)
                .contextExtractor(req->req instanceof Validated v
                        ? McpTransportContext.create(Map.of(CTX,v.gate)) : McpTransportContext.EMPTY).build();
        sdk.setMcpHandler(new McpStatelessServerHandler() {
            @Override public Mono<McpSchema.JSONRPCResponse> handleRequest(McpTransportContext context,McpSchema.JSONRPCRequest request) {
                // Per-request immutable context only; never session/browser/current organization.
                return Mono.fromSupplier(()->process(context,request));
            }
            @Override public Mono<Void> handleNotification(McpTransportContext c,McpSchema.JSONRPCNotification n) {
                return Mono.empty(); // ingress rejects all notifications in this narrow proof
            }
        });
    }

    @Override protected void service(HttpServletRequest request,HttpServletResponse response) throws IOException,ServletException {
        response.setHeader("Cache-Control","no-store");
        Validated ready;
        try { ready=validate(request); }
        catch(Exception denied) { deny(response); return; }
        // All untrusted body fields checked; only the canonical equivalent is sent to the SDK
        // parser because the exact SDK logs deserialize/handler exception messages.
        ((Servlet)sdk).service(ready,response);
    }

    private Validated validate(HttpServletRequest req) throws IOException {
        if (!"POST".equals(req.getMethod()) || !ENDPOINT.equals(req.getRequestURI())
                || req.getQueryString()!=null || !"127.0.0.1".equals(req.getRemoteAddr())
                || !"127.0.0.1".equals(req.getServerName())
                || req.getHeader("Cookie")!=null || req.getHeader("Origin")!=null
                || req.getHeader("X-Organization-Id")!=null || req.getHeader("Mcp-Session-Id")!=null
                || req.getHeader("Content-Encoding")!=null
                || !"application/json".equals(single(req,"Content-Type"))
                || !"application/json, text/event-stream".equals(single(req,"Accept"))
                || req.getContentLengthLong()>MAX) throw invalid();
        String authorization=single(req,"Authorization");
        if (authorization==null || !authorization.startsWith("Bearer ")) throw invalid();
        String token=authorization.substring(7);
        if(McpServicePrincipalVerifier.digestForLookup(token).isEmpty()) throw invalid();
        byte[] body=req.getInputStream().readNBytes(MAX+1);
        if(body.length>MAX) throw invalid();
        JsonNode root=JSON.readTree(body);
        if(!keys(root,Set.of("jsonrpc","id","method","params"))
                || !"2.0".equals(root.path("jsonrpc").textValue())
                || !root.path("id").isInt() || root.path("id").intValue()<1
                || !root.path("method").isTextual()) throw invalid();
        JsonNode params=root.path("params");
        String method=root.path("method").textValue(),tool=null,cursor=null,key=null;
        Scope scope;
        switch(method) {
            case "tools/list" -> {
                if(!params.isObject() || params.size()>1
                        || params.size()==1 && (!keys(params,Set.of("cursor")) || !isName(params.path("cursor")))) throw invalid();
                if(params.size()==1) cursor=params.path("cursor").textValue();
                key=single(req,"X-WAP-Idempotency-Key");
                if(key==null || !key.matches("[A-Za-z0-9_-]{16,64}")) throw invalid();
                scope=Scope.DISCOVER;
            }
            case "tools/call" -> {
                if(!keys(params,Set.of("name","arguments")) || !isName(params.path("name"))
                        || !params.path("arguments").isObject() || !params.path("arguments").isEmpty()) throw invalid();
                tool=params.path("name").textValue();
                key=single(req,"X-WAP-Idempotency-Key");
                if(key==null || !key.matches("[A-Za-z0-9_-]{16,64}")) throw invalid();
                scope=Scope.INVOKE;
            }
            default -> throw invalid();
        }
        // First verify authorization before SDK. Store/discovery independently verify again.
        if(verifier.verify(token,scope).isEmpty()) throw invalid();
        return new Validated(req,JSON.writeValueAsBytes(root),new Gate(token,key,method,tool,cursor));
    }

    private McpSchema.JSONRPCResponse process(McpTransportContext ctx,McpSchema.JSONRPCRequest req) {
        Object id=req.id();
        try {
            if (!(ctx.get(CTX) instanceof Gate g) || !g.method().equals(req.method())) return denied(id);
            if ("tools/list".equals(req.method())) {
                var page=discovery.discover(new McpCatalogAccessStore.Request(g.token(),g.cursor(),g.idempotency(),20));
                if(page.isEmpty()) return denied(id);
                List<Map<String,Object>> tools=page.get().tools().stream().map(t->Map.<String,Object>of(
                        "name",t.name(),"description","Start an empty-input workflow; returns execution ID only",
                        "inputSchema",Map.of("type","object","properties",Map.of(),"additionalProperties",false))).toList();
                Map<String,Object> result=new LinkedHashMap<>();
                result.put("tools",tools);
                if(page.get().nextAfterName()!=null) result.put("nextCursor",page.get().nextAfterName());
                return McpSchema.JSONRPCResponse.result(id,result);
            }
            if (!"tools/call".equals(req.method())) return denied(id);
            var result=store.admit(new McpAdmissionStore.Request(g.token(),g.tool(),g.idempotency()));
            if (!(result.status()==McpAdmissionStore.Status.ACCEPTED || result.status()==McpAdmissionStore.Status.REPLAYED)
                    || result.rootId()==null) return denied(id);
            return McpSchema.JSONRPCResponse.result(id,Map.of("content",List.of(Map.of("type","text","text",result.rootId()))));
        } catch(RuntimeException denied) { return denied(id); }
    }
    private static boolean keys(JsonNode node,Set<String> set) {
        if(node==null || !node.isObject() || node.size()!=set.size()) return false;
        Iterator<String> it=node.fieldNames(); while(it.hasNext()) if(!set.contains(it.next())) return false;
        return true;
    }
    private static boolean isName(JsonNode node){return node.isTextual() && node.textValue().matches("[A-Za-z0-9_.-]{1,64}");}
    private static String single(HttpServletRequest req,String header) throws IOException {
        var values=req.getHeaders(header);
        if(values==null || !values.hasMoreElements()) return null;
        String one=values.nextElement(); if(values.hasMoreElements() || one.length()>256) throw invalid();
        return one;
    }
    private static IOException invalid(){return new IOException("MCP request unavailable");}
    private static McpSchema.JSONRPCResponse denied(Object id) {
        return McpSchema.JSONRPCResponse.error(id,new McpSchema.JSONRPCResponse.JSONRPCError(-32603,"MCP request unavailable"));
    }
    private static void deny(HttpServletResponse response) throws IOException {
        response.setStatus(404);response.setContentType("application/json");
        response.getWriter().write("{\"message\":\"MCP request unavailable\"}");
    }
    @Override public void destroy(){sdk.destroy();super.destroy();}

    private static final class Validated extends HttpServletRequestWrapper {
        private final byte[] body; private final Gate gate;
        Validated(HttpServletRequest request,byte[] body,Gate gate){super(request);this.body=body;this.gate=gate;}
        @Override public int getContentLength(){return body.length;}
        @Override public long getContentLengthLong(){return body.length;}
        @Override public BufferedReader getReader(){return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body),StandardCharsets.UTF_8));}
        @Override public ServletInputStream getInputStream() {
            var source=new ByteArrayInputStream(body);
            return new ServletInputStream(){
                @Override public boolean isFinished(){return source.available()==0;}
                @Override public boolean isReady(){return true;}
                @Override public void setReadListener(ReadListener listener){throw new UnsupportedOperationException();}
                @Override public int read(){return source.read();}
            };
        }
        private static boolean hidden(String name){return "Authorization".equalsIgnoreCase(name)||"X-WAP-Idempotency-Key".equalsIgnoreCase(name);}
        @Override public String getHeader(String name){return hidden(name)?null:super.getHeader(name);}
        @Override public Enumeration<String> getHeaders(String name){return hidden(name)?Collections.emptyEnumeration():super.getHeaders(name);}
        @Override public Enumeration<String> getHeaderNames(){
            var names=Collections.list(super.getHeaderNames()).stream().filter(n->!hidden(n)).toList();
            return Collections.enumeration(names);
        }
    }
}
