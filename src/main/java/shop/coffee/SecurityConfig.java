package shop.coffee;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfig {
    @Bean
    InMemoryUserDetailsManager owner(@Value("${shop.owner-hash}") String hash) {
        return new InMemoryUserDetailsManager(User.withUsername("owner")
                .password("{bcrypt}" + hash).roles("OWNER").build());
    }

    @Bean
    @Order(1)
    SecurityFilterChain ownerRoutes(HttpSecurity security, ObjectMapper json) throws Exception {
        AuthenticationEntryPoint challenge = (request, response, exception) -> {
            response.setStatus(401);
            response.setHeader("WWW-Authenticate", "Basic realm=\"coffee\"");
            response.setContentType("application/json");
            json.writeValue(response.getOutputStream(),
                    new Model.ApiError("UNAUTHORIZED", "Owner authentication required."));
        };
        return security.securityMatcher("/api/v1/owner/**")
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().hasRole("OWNER"))
                .exceptionHandling(e -> e.authenticationEntryPoint(challenge)
                        .accessDeniedHandler((request, response, exception) -> {
                            response.setStatus(403);
                            response.setContentType("application/json");
                            json.writeValue(response.getOutputStream(),
                                    new Model.ApiError("FORBIDDEN", "Request is not permitted."));
                        }))
                .httpBasic(b -> b.authenticationEntryPoint(challenge))
                .build();
    }

    @Bean
    SecurityFilterChain publicRoutes(HttpSecurity security) throws Exception {
        return security.csrf(c -> c.ignoringRequestMatchers("/api/v1/menu", "/api/v1/orders", "/api/v1/orders/**"))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.requestMatchers("/api/v1/menu", "/api/v1/orders",
                        "/api/v1/orders/**", "/actuator/health", "/error").permitAll()
                        .anyRequest().denyAll())
                .build();
    }
}
