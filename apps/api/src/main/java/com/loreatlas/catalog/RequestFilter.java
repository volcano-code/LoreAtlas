package com.loreatlas.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.util.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestFilter extends OncePerRequestFilter {
    private static final int MAX_BODY = 2*1024*1024;
    private final ObjectMapper mapper;
    public RequestFilter(ObjectMapper mapper) { this.mapper=mapper; }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain) throws ServletException,IOException {
        String requestId=UUID.randomUUID().toString(); request.setAttribute("requestId",requestId);
        response.setHeader("X-Request-Id",requestId);
        response.setHeader("X-Content-Type-Options","nosniff");
        response.setHeader("Cache-Control","no-store");
        String path = request.getRequestURI();
        boolean imports = path.equals("/api/v1/imports") || path.startsWith("/api/v1/imports/");
        boolean part = imports && "PUT".equals(request.getMethod()) && path.matches("/api/v1/imports/[^/]+/parts/[^/]+");
        if (imports) {
            // Reject multipart bodies before the servlet can spool files to disk.
            String type = String.valueOf(request.getContentType()).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (type.startsWith("multipart/") || (part && !type.equals("application/octet-stream"))) {
                response.setStatus(415);
                response.setContentType("application/json");
                mapper.writeValue(response.getOutputStream(), Map.of("error", Map.of("code", "UNSUPPORTED_MEDIA_TYPE",
                        "message", "Use application/octet-stream for parts and JSON for metadata"), "requestId", requestId));
                return;
            }
        }
        if (Set.of("POST","PUT","PATCH").contains(request.getMethod())) {
            // Binary parts are bounded by the upload controller, after authentication.
            // Never copy their contents into the general JSON request wrapper.
            if (part) {
                if (request.getContentLengthLong() > DocumentImportService.PART_SIZE) tooLarge(response, requestId);
                else chain.doFilter(request, response);
                return;
            }
            int maxBody = imports ? 8*1024
                    : request.getRequestURI().startsWith("/api/v1/auth/") ? 8*1024
                    : request.getRequestURI().equals("/api/v1/me/corrections") ? 32*1024
                    : request.getRequestURI().startsWith("/api/v1/admin/corrections/") ? 16*1024
                    : request.getRequestURI().equals("/api/v1/me/shelf/import") ? 128*1024
                    : request.getRequestURI().equals("/api/v1/reading-plans/preview") ? 64*1024
                    : request.getRequestURI().startsWith("/api/v1/me/") ? 64*1024 : MAX_BODY;
            if (request.getContentLengthLong()>maxBody) { tooLarge(response,requestId); return; }
            byte[] bytes=request.getInputStream().readNBytes(maxBody+1);
            if (bytes.length>maxBody) { tooLarge(response,requestId); return; }
            HttpServletRequest wrapped=new HttpServletRequestWrapper(request) {
                @Override public ServletInputStream getInputStream() {
                    ByteArrayInputStream stream=new ByteArrayInputStream(bytes);
                    return new ServletInputStream() {
                        @Override public int read() { return stream.read(); }
                        @Override public int read(byte[] b,int off,int len) { return stream.read(b,off,len); }
                        @Override public boolean isFinished() { return stream.available()==0; }
                        @Override public boolean isReady() { return true; }
                        @Override public void setReadListener(ReadListener listener) { throw new IllegalStateException("Blocking request body"); }
                    };
                }
                @Override public BufferedReader getReader() { return new BufferedReader(new InputStreamReader(getInputStream(),java.nio.charset.StandardCharsets.UTF_8)); }
            };
            chain.doFilter(wrapped,response);
        } else chain.doFilter(request,response);
    }
    private void tooLarge(HttpServletResponse response,String requestId) throws IOException {
        response.setStatus(413); response.setContentType("application/json");
        mapper.writeValue(response.getOutputStream(),Map.of("error",Map.of("code","PAYLOAD_TOO_LARGE","message","Request body exceeds this endpoint's size limit"),"requestId",requestId));
    }
}
