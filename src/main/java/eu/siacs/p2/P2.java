package eu.siacs.p2;

import com.google.common.base.Strings;
import eu.siacs.p2.controller.PushController;
import eu.siacs.p2.persistance.TargetStore;
import eu.siacs.p2.xmpp.extensions.push.Notification;
import java.security.SecureRandom;
import java.security.Security;
import java.util.Locale;
import org.apache.commons.cli.*;
import org.conscrypt.Conscrypt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;
import rocks.xmpp.core.XmppException;
import rocks.xmpp.core.session.Extension;
import rocks.xmpp.core.session.XmppSessionConfiguration;
import rocks.xmpp.core.session.debug.ConsoleDebugger;
import rocks.xmpp.extensions.commands.model.Command;
import rocks.xmpp.extensions.component.accept.ExternalComponent;
import rocks.xmpp.extensions.disco.ServiceDiscoveryManager;
import rocks.xmpp.extensions.muc.model.Muc;
import rocks.xmpp.extensions.pubsub.model.PubSub;

public class P2 {

    static {
        // Must run before the first logger is created.
        final String logLevel = System.getenv("P2_LOG_LEVEL");
        if (!Strings.isNullOrEmpty(logLevel)) {
            System.setProperty(
                    "org.slf4j.simpleLogger.defaultLogLevel", logLevel.toLowerCase(Locale.ROOT));
        }
        // Route java.util.logging (used by the XMPP library) through slf4j.
        SLF4JBridgeHandler.removeHandlersForRootLogger();
        SLF4JBridgeHandler.install();
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(P2.class);

    // Log every failed connection attempt up to this many, then only once a minute.
    private static final int LOG_EVERY_N_FAILURES = 12;

    private static final int CONNECT_SETTLE_TIME = 1000;

    public static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Options OPTIONS;
    private static final int RETRY_INTERVAL = 5000;

    private static Configuration configuration;

    static {
        OPTIONS = new Options();
        OPTIONS.addOption(new Option("c", "config", true, "Path to the config file"));
    }

    public static void main(final String... args) {
        try {
            main(new DefaultParser().parse(OPTIONS, args));
        } catch (final ParseException e) {
            LOGGER.error("Invalid command line: {}", e.getMessage());
            System.exit(1);
        }
    }

    private static void main(final CommandLine commandLine) {
        final String config = commandLine.getOptionValue('c');
        if (Strings.isNullOrEmpty(config)) {
            configuration = EnvironmentConfiguration.create();
        } else {
            configuration = FileConfiguration.read(config);
        }

        configuration.validate();

        LOGGER.info(
                "Starting p2 as component {}, XMPP server {}:{}",
                configuration.jid(),
                configuration.host(),
                configuration.port());

        // Initialize push services and database now, so configuration problems show up at
        // startup rather than on the first push.
        final var services = PushServiceManager.configuredServices();
        if (!services.isEmpty()) {
            LOGGER.info("Push services enabled: {}", services);
        }
        TargetStore.getInstance();

        Security.insertProviderAt(Conscrypt.newProvider(), 1);

        final XmppSessionConfiguration.Builder builder = XmppSessionConfiguration.builder();

        builder.extensions(Extension.of(Notification.class));

        if (configuration.debug()) {
            builder.debugger(ConsoleDebugger.class);
        }

        final var externalComponent =
                ExternalComponent.create(
                        configuration.jid(),
                        configuration.sharedSecret(),
                        builder.build(),
                        configuration.host(),
                        configuration.port());

        final var pushController = new PushController(externalComponent);

        externalComponent.addIQHandler(Command.class, pushController::commandHandler, false);
        externalComponent.addIQHandler(PubSub.class, pushController::pubSubHandler, false);

        externalComponent.getManager(ServiceDiscoveryManager.class).setEnabled(false);
        externalComponent.disableFeature(Muc.NAMESPACE);

        connectAndKeepRetrying(externalComponent);
    }

    private static void connectAndKeepRetrying(final ExternalComponent component) {
        final var server = configuration.host() + ":" + configuration.port();
        int failures = 0;
        while (true) {
            String failure;
            try {
                component.connect();
                // When the server rejects the handshake, connect() sometimes returns normally
                // and the session closes a moment later. Wait briefly before reporting success.
                Utils.sleep(CONNECT_SETTLE_TIME);
                failure =
                        component.isConnected()
                                ? null
                                : "server closed the connection right after the handshake";
            } catch (final XmppException e) {
                failure = describe(e);
            }
            if (failure == null) {
                LOGGER.info(
                        "Connected to XMPP server {} as component {}{}",
                        server,
                        configuration.jid(),
                        failures > 0 ? String.format(" (after %d failed attempts)", failures) : "");
                failures = 0;
                while (component.isConnected()) {
                    Utils.sleep(500);
                }
                LOGGER.warn(
                        "Lost connection to XMPP server {}, reconnecting in {} s",
                        server,
                        RETRY_INTERVAL / 1000);
            } else {
                failures++;
                if (failures <= LOG_EVERY_N_FAILURES || failures % LOG_EVERY_N_FAILURES == 0) {
                    LOGGER.warn(
                            "Could not connect to XMPP server {} as component {}: {}{}. Retrying"
                                    + " in {} s (attempt {})",
                            server,
                            configuration.jid(),
                            failure,
                            failure.contains("not-authorized") || failure.contains("handshake")
                                    ? " (check that jid and sharedSecret match the XMPP"
                                            + " server's component configuration)"
                                    : "",
                            RETRY_INTERVAL / 1000,
                            failures);
                }
                if (failures == LOG_EVERY_N_FAILURES) {
                    LOGGER.warn("Still failing; logging further attempts only once a minute");
                }
            }
            Utils.sleep(RETRY_INTERVAL);
        }
    }

    /** The exception's message followed by its distinct causes, e.g. "...: Connection refused". */
    private static String describe(final Throwable throwable) {
        final var description = new StringBuilder(String.valueOf(throwable.getMessage()));
        appendCauses(description, throwable, new java.util.HashSet<>());
        return description.toString();
    }

    private static void appendCauses(
            final StringBuilder description,
            final Throwable throwable,
            final java.util.Set<String> seen) {
        // The XMPP library reports the underlying errors (unknown host, connection refused)
        // as causes or as suppressed exceptions.
        final var related = new java.util.ArrayList<Throwable>();
        if (throwable.getCause() != null) {
            related.add(throwable.getCause());
        }
        related.addAll(java.util.Arrays.asList(throwable.getSuppressed()));
        for (final var cause : related) {
            final var message =
                    cause.getMessage() == null
                            ? cause.getClass().getSimpleName()
                            : cause.getClass().getSimpleName() + " " + cause.getMessage();
            if (seen.add(message) && !description.toString().contains(message)) {
                description.append(": ").append(message);
            }
            appendCauses(description, cause, seen);
        }
    }

    public static Configuration getConfiguration() {
        return configuration;
    }
}
