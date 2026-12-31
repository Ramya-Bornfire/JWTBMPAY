package com.bornfire.security;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.servlet.FilterChain;
import javax.servlet.ReadListener;
import javax.servlet.ServletException;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import com.bornfire.security.HybridCryptoService.EncryptedEnvelope;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Transparently decrypts incoming requests and encrypts outgoing responses using
 * RSA-2048-OAEP (SHA-256) + AES-256-GCM with the client-pinned public key.
 *
 * PSU_Device_ID is never used for key derivation.
 */
@Component
public class HybridCryptoFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(HybridCryptoFilter.class);

    public static final String HEADER_CRYPTO_VERSION = "X-Crypto-Version";
    public static final String HEADER_CRYPTO_RESPONSE = "X-Crypto-Response";
    public static final String HEADER_ENC_KEY = "X-Enc-Key";
    public static final String HEADER_KEY_ID = "X-Crypto-Key-Id";
    public static final String HEADER_ORIG_CONTENT_TYPE = "X-Orig-Content-Type";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private HybridCryptoService hybridCryptoService;

    @Value("${crypto.enforce:true}")
    private boolean enforceEncryption;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        String cryptoVersion = request.getHeader(HEADER_CRYPTO_VERSION);
        String wrappedKey = request.getHeader(HEADER_ENC_KEY);
        String clientKeyId = request.getHeader(HEADER_KEY_ID);

        if (!HybridCryptoService.CRYPTO_VERSION.equals(cryptoVersion)
                || wrappedKey == null || wrappedKey.trim().isEmpty()) {
            if (enforceEncryption) {
                writeJsonError(response, HttpServletResponse.SC_BAD_REQUEST,
                        "Encrypted transport required. Please update the application.");
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        if (clientKeyId != null && !clientKeyId.trim().isEmpty()
                && !clientKeyId.trim().equals(hybridCryptoService.getKeyId())) {
            writeJsonError(response, HttpServletResponse.SC_CONFLICT,
                    "Application security key mismatch. Please update the application.");
            return;
        }

        byte[] aesKey = null;
        try {
            try {
                aesKey = hybridCryptoService.unwrapAesKey(wrappedKey);
            } catch (Exception e) {
                logger.warn("Failed to unwrap session key for {}: {}", request.getServletPath(), e.getMessage());
                writeJsonError(response, HttpServletResponse.SC_BAD_REQUEST,
                        "Unable to process encrypted request. Please try again.");
                return;
            }

            HttpServletRequest requestToUse = request;
            String contentType = request.getContentType();
            boolean isMultipart = contentType != null
                    && contentType.toLowerCase().startsWith("multipart/");
            String method = request.getMethod();
            boolean mayHaveBody = "POST".equalsIgnoreCase(method)
                    || "PUT".equalsIgnoreCase(method)
                    || "PATCH".equalsIgnoreCase(method);

            if (mayHaveBody && !isMultipart) {
                byte[] rawBody = StreamUtils.copyToByteArray(request.getInputStream());
                if (rawBody.length > 0) {
                    EncryptedEnvelope envelope = OBJECT_MAPPER.readValue(rawBody, EncryptedEnvelope.class);
                    if (envelope == null || envelope.getIv() == null || envelope.getData() == null) {
                        writeJsonError(response, HttpServletResponse.SC_BAD_REQUEST,
                                "Invalid encrypted request payload.");
                        return;
                    }
                    byte[] decryptedBytes = hybridCryptoService.decryptAesGcm(
                            envelope.getIv(), envelope.getData(), aesKey);
                    String origContentType = request.getHeader(HEADER_ORIG_CONTENT_TYPE);
                    if (origContentType == null || origContentType.trim().isEmpty()) {
                        origContentType = MediaType.APPLICATION_JSON_VALUE;
                    }
                    requestToUse = new DecryptedRequestWrapper(request, decryptedBytes, origContentType);
                }
            }

            ContentCachingResponseWrapper responseWrapper = new ContentCachingResponseWrapper(response);
            chain.doFilter(requestToUse, responseWrapper);

            byte[] responseBytes = responseWrapper.getContentAsByteArray();
            if (responseBytes.length > 0) {
                EncryptedEnvelope outEnvelope = hybridCryptoService.encryptAesGcm(responseBytes, aesKey);
                byte[] encryptedJson = OBJECT_MAPPER.writeValueAsBytes(outEnvelope);

                response.setHeader(HEADER_CRYPTO_RESPONSE, HybridCryptoService.CRYPTO_VERSION);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setContentLength(encryptedJson.length);
                response.getOutputStream().write(encryptedJson);
                response.getOutputStream().flush();
            } else {
                responseWrapper.copyBodyToResponse();
            }
        } catch (Exception e) {
            logger.warn("Hybrid encryption/decryption failure for {}: {}", request.getServletPath(), e.getMessage());
            if (!response.isCommitted()) {
                writeJsonError(response, HttpServletResponse.SC_BAD_REQUEST,
                        "Unable to process encrypted request. Please try again.");
            }
        } finally {
            if (aesKey != null) {
                Arrays.fill(aesKey, (byte) 0);
            }
        }
    }

    private void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.resetBuffer();
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        String body = "{\"status\":\"Failed\",\"message\":\"" + message + "\"}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
        response.getOutputStream().flush();
    }

    private static class DecryptedRequestWrapper extends HttpServletRequestWrapper {
        private final byte[] body;
        private final String contentType;

        DecryptedRequestWrapper(HttpServletRequest request, byte[] body, String contentType) {
            super(request);
            this.body = body;
            this.contentType = contentType;
        }

        @Override
        public ServletInputStream getInputStream() {
            final ByteArrayInputStream bais = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // Synchronous wrapper
                }

                @Override
                public int read() {
                    return bais.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public String getContentType() {
            return contentType;
        }

        @Override
        public String getHeader(String name) {
            if ("content-type".equalsIgnoreCase(name)) {
                return contentType;
            }
            if ("content-length".equalsIgnoreCase(name)) {
                return String.valueOf(body.length);
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if ("content-type".equalsIgnoreCase(name)) {
                return Collections.enumeration(Collections.singletonList(contentType));
            }
            if ("content-length".equalsIgnoreCase(name)) {
                return Collections.enumeration(Collections.singletonList(String.valueOf(body.length)));
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = new LinkedHashSet<>();
            Enumeration<String> parent = super.getHeaderNames();
            if (parent != null) {
                while (parent.hasMoreElements()) {
                    names.add(parent.nextElement());
                }
            }
            names.add("Content-Type");
            names.add("Content-Length");
            return Collections.enumeration(names);
        }
    }
}
