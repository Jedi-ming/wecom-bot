package io.github.jediming.wecombot.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.Base64;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 管理页面登录：HTTP Basic，用户名固定为 admin。未配置密码时整个页面关闭。 */
@Component
public class AdminAuthFilter extends OncePerRequestFilter {
    private final String password;

    public AdminAuthFilter(@Value("${admin.password:}") String password) {
        this.password = password;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 容器解码后的路径，避免用编码绕过
        String path = request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo());
        return !path.toLowerCase().startsWith("/admin");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!StringUtils.hasText(password)) {
            response.sendError(403);
            return;
        }
        String expected = "Basic " + Base64.getEncoder().encodeToString(("admin:" + password).getBytes(UTF_8));
        String actual = request.getHeader("Authorization");
        if (actual == null || !MessageDigest.isEqual(expected.getBytes(UTF_8), actual.getBytes(UTF_8))) {
            response.setHeader("WWW-Authenticate", "Basic realm=\"wecom-bot\", charset=\"UTF-8\"");
            response.sendError(401);
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "default-src 'self'; style-src 'self'; frame-ancestors 'none'");
        chain.doFilter(request, response);
    }
}
