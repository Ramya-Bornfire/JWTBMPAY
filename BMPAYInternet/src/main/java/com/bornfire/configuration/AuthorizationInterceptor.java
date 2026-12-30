package com.bornfire.configuration;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class AuthorizationInterceptor implements HandlerInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(AuthorizationInterceptor.class);

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String authenticatedMerchantId = (String) request.getAttribute("authenticatedMerchantId");

        // If not authenticated (e.g., permitAll endpoints), skip
        if (authenticatedMerchantId == null) {
            return true;
        }

        String reqMerchantUserId = request.getParameter("merchant_user_id");
        if (reqMerchantUserId != null && !reqMerchantUserId.equals(authenticatedMerchantId)) {
            logger.warn("Authorization failed: Requested merchant_user_id {} does not match authenticated merchantId {}", reqMerchantUserId, authenticatedMerchantId);
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.getWriter().write("Access Denied: You do not have permission to access this resource.");
            return false;
        }

        String reqMerchantId = request.getParameter("merchant_id");
        if (reqMerchantId != null && !reqMerchantId.equals(authenticatedMerchantId)) {
            logger.warn("Authorization failed: Requested merchant_id {} does not match authenticated merchantId {}", reqMerchantId, authenticatedMerchantId);
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.getWriter().write("Access Denied: You do not have permission to access this resource.");
            return false;
        }

        return true;
    }
}
