package com.oracle.demo.configwebhook;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class DatabaseController {
    private final JdbcTemplate jdbc;

    public DatabaseController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/db/identity")
    public Map<String, Object> identity() {
        return jdbc.queryForMap("""
                select sys_context('USERENV', 'DB_NAME') as database_name,
                       sys_context('USERENV', 'SERVICE_NAME') as service_name,
                       sys_context('USERENV', 'SESSION_USER') as session_user
                from dual
                """);
    }
}
