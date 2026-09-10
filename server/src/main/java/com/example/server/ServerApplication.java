package com.example.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.net.URI;

@SpringBootApplication
public class ServerApplication {

    public static void main(String[] args) {
        configureDatabaseUrl();
        SpringApplication.run(ServerApplication.class, args);
    }

    private static void configureDatabaseUrl() {
        String dbUrl = System.getenv("SPRING_DATASOURCE_URL");
        if (dbUrl == null || dbUrl.trim().isEmpty()) {
            dbUrl = System.getenv("DATABASE_URL");
        }
        if (dbUrl == null || dbUrl.trim().isEmpty()) {
            dbUrl = System.getenv("INTERNAL_DATABASE_URL");
        }

        if (dbUrl != null && !dbUrl.trim().isEmpty()) {
            dbUrl = dbUrl.trim();
            try {
                if (dbUrl.startsWith("postgres://") || dbUrl.startsWith("postgresql://")) {
                    String cleanUrl = dbUrl.replace("postgres://", "http://").replace("postgresql://", "http://");
                    URI uri = new URI(cleanUrl);

                    String host = uri.getHost();
                    int port = uri.getPort() == -1 ? 5432 : uri.getPort();
                    String path = uri.getPath();

                    String jdbcUrl = "jdbc:postgresql://" + host + ":" + port + path;
                    System.setProperty("spring.datasource.url", jdbcUrl);

                    if (uri.getUserInfo() != null) {
                        String[] userInfo = uri.getUserInfo().split(":");
                        if (userInfo.length > 0 && !userInfo[0].isEmpty()) {
                            System.setProperty("spring.datasource.username", userInfo[0]);
                        }
                        if (userInfo.length > 1 && !userInfo[1].isEmpty()) {
                            System.setProperty("spring.datasource.password", userInfo[1]);
                        }
                    }
                    System.out.println("[SERVER DB CONFIG] Configured JDBC datasource URL: " + jdbcUrl);
                } else if (!dbUrl.startsWith("jdbc:")) {
                    System.setProperty("spring.datasource.url", "jdbc:" + dbUrl);
                } else {
                    System.setProperty("spring.datasource.url", dbUrl);
                }
            } catch (Exception e) {
                System.err.println("[SERVER DB CONFIG] Warning: Could not parse database URL: " + e.getMessage());
            }
        }
    }
}
