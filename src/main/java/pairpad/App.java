package pairpad;

import jakarta.servlet.ServletContext;
import jakarta.servlet.SessionTrackingMode;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.http.Rfc6265CookieProcessor;
import org.apache.tomcat.websocket.server.WsSci;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** Starts everything and connects the parts together. */
public class App implements AutoCloseable {
    private final Tomcat tomcat = new Tomcat();
    private final Database db;
    private final RoomHub hub;

    public App(Config config) throws Exception {
        db = new Database(config.dbUrl(), config.dbUser(), config.dbPassword());
        RoomStore rooms = new RoomStore(db);
        hub = new RoomHub(rooms, config.redisUrl().isBlank()
                ? new MemoryLiveStore() : new RedisLiveStore(config.redisUrl()));

        Path workDir = Files.createTempDirectory("pairpad");
        tomcat.setBaseDir(workDir.toString());
        tomcat.setPort(config.port());
        tomcat.getConnector();

        Context context = tomcat.addContext("", workDir.toString());
        context.setSessionTimeout(12 * 60);
        context.setUseHttpOnly(true);
        Rfc6265CookieProcessor cookies = new Rfc6265CookieProcessor();
        cookies.setSameSiteCookies("lax");
        context.setCookieProcessor(cookies);

        Tomcat.addServlet(context, "auth", new AuthServlet(new UserStore(db), hub));
        Tomcat.addServlet(context, "rooms", new RoomServlet(rooms, hub, new CodeRunner(config.runnerUrl())));
        Tomcat.addServlet(context, "static", new StaticServlet());
        context.addServletMappingDecoded("/api/auth/*", "auth");
        context.addServletMappingDecoded("/api/rooms/*", "rooms");
        context.addServletMappingDecoded("/", "static");

        context.addServletContainerInitializer(new WsSci(), null);
        context.addServletContainerInitializer((classes, servletContext) -> {
            servletContext.setSessionTrackingModes(Set.of(SessionTrackingMode.COOKIE));
            servletContext.getSessionCookieConfig().setSecure(config.secureCookies());
            addSocket(servletContext, rooms);
        }, null);
    }

    private void addSocket(ServletContext context, RoomStore rooms) {
        ServerContainer sockets = (ServerContainer) context.getAttribute(ServerContainer.class.getName());
        try {
            sockets.addEndpoint(ServerEndpointConfig.Builder.create(RoomSocket.class, "/ws/rooms/{code}")
                    .configurator(new RoomSocket.Configurator(rooms, hub)).build());
        } catch (jakarta.websocket.DeploymentException e) {
            throw new IllegalStateException(e);
        }
    }

    public void start() throws LifecycleException {
        tomcat.start();
    }

    public int port() {
        return tomcat.getConnector().getLocalPort();
    }

    @Override
    public void close() throws LifecycleException {
        tomcat.stop();
        tomcat.destroy();
        hub.close();
        db.close();
    }

    public static void main(String[] args) throws Exception {
        App app = new App(Config.fromEnv(System.getenv()));
        app.start();
        System.out.println("PairPad is running at http://localhost:" + app.port());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                app.close();
            } catch (LifecycleException e) {
                e.printStackTrace();
            }
        }));
        app.tomcat.getServer().await();
    }
}
