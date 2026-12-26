package pairpad;

import java.util.Map;

/** Settings come from environment variables, so no password ever lives in the code. */
public record Config(int port, String dbUrl, String dbUser, String dbPassword, String redisUrl,
                     String runnerUrl, boolean secureCookies) {

    public static Config fromEnv(Map<String, String> env) {
        String password = env.get("DB_PASSWORD");
        if (password == null) {
            throw new IllegalStateException("Set DB_PASSWORD before starting PairPad. See .env.example.");
        }
        return new Config(
                Integer.parseInt(env.getOrDefault("PORT", "8080")),
                env.getOrDefault("DB_URL", "jdbc:mysql://localhost:3306/pairpad"),
                env.getOrDefault("DB_USER", "pairpad"),
                password,
                env.getOrDefault("REDIS_URL", ""),
                env.getOrDefault("RUNNER_URL", ""),
                Boolean.parseBoolean(env.getOrDefault("SECURE_COOKIES", "false")));
    }
}
