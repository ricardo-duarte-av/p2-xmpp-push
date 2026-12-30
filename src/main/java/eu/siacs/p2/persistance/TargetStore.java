package eu.siacs.p2.persistance;

import com.google.common.collect.ImmutableMap;
import eu.siacs.p2.Configuration;
import eu.siacs.p2.P2;
import eu.siacs.p2.persistance.converter.JidConverter;
import eu.siacs.p2.pojo.Service;
import eu.siacs.p2.pojo.Target;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sql2o.Connection;
import org.sql2o.Sql2o;
import org.sql2o.converters.Converter;
import org.sql2o.quirks.NoQuirks;
import org.sql2o.quirks.Quirks;
import rocks.xmpp.addr.Jid;

public class TargetStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(TargetStore.class);

    private static final Map<Class, Converter> CONVERTERS;
    private static final String CREATE_TARGET_TABLE =
            "create table if not exists target(service char(4), device CHAR(40) NOT NULL, channel"
                    + " CHAR(40) NOT NULL DEFAULT '', domain varchar(253), token varchar(255), node"
                    + " char(12), secret char(24), primary key(device, channel))";
    private static final String CREATE_NODE_DOMAIN_INDEX =
            "create index if not exists nodeDomain on target(node,domain)";
    private static TargetStore INSTANCE = null;

    static {
        try {
            CONVERTERS =
                    new ImmutableMap.Builder<Class, Converter>()
                            .put(Jid.class, new JidConverter())
                            .put(Class.forName("rocks.xmpp.addr.FullJid"), new JidConverter())
                            .put(Class.forName("rocks.xmpp.addr.FullJid$1"), new JidConverter())
                            .build();
        } catch (final ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private final Sql2o database;

    // SQLite allows only one writer at a time; serialize writes instead of failing with
    // SQLITE_BUSY when pushes are handled concurrently. Other databases need no lock.
    private final Lock writeLock;

    private TargetStore() {
        final Configuration configuration = P2.getConfiguration();
        final Quirks quirks = new NoQuirks(CONVERTERS);
        database =
                new Sql2o(
                        configuration.dbUrl(),
                        configuration.dbUsername().orElse(null),
                        configuration.dbPassword().orElse(null),
                        quirks);
        final boolean sqlite = configuration.dbUrl().startsWith("jdbc:sqlite:");
        this.writeLock = sqlite ? new ReentrantLock() : null;
        try (final Connection connection = database.open()) {
            if (sqlite) {
                // WAL lets reads proceed while a write is in progress. The setting is
                // stored in the database file.
                connection.createQuery("PRAGMA journal_mode=WAL").executeScalar();
            }
            connection.createQuery(CREATE_TARGET_TABLE).executeUpdate();
            connection.createQuery(CREATE_NODE_DOMAIN_INDEX).executeUpdate();
        }
        // Leave out URL parameters, which may contain credentials.
        LOGGER.info("Using database {}", configuration.dbUrl().split("\\?", 2)[0]);
    }

    public static synchronized TargetStore getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new TargetStore();
        }
        return INSTANCE;
    }

    private <T> T write(final Supplier<T> operation) {
        if (writeLock == null) {
            return operation.get();
        }
        writeLock.lock();
        try {
            return operation.get();
        } finally {
            writeLock.unlock();
        }
    }

    public void create(final Target target) {
        write(() -> {
            try (final var connection = database.open()) {
                connection
                        .createQuery(
                                "INSERT INTO target"
                                        + " (service,device,domain,token,node,secret)"
                                        + " VALUES(:service,:device,:domain,:token,:node,:secret)")
                        .bind(target)
                        .executeUpdate();
            }
            return null;
        });
    }

    public Target find(final Jid domain, final String node) {
        try (final var connection = database.open()) {
            return connection
                    .createQuery(
                            "select service,device,domain,token,node,secret from target where"
                                    + " domain=:domain and node=:node limit 1")
                    .addParameter("domain", domain)
                    .addParameter("node", node)
                    .executeAndFetchFirst(Target.class);
        }
    }

    public Target find(final Service service, final String device) {
        try (final var connection = database.open()) {
            return connection
                    .createQuery(
                            "select service,device,domain,token,node,secret from target"
                                    + " where service=:service and device=:device")
                    .addParameter("service", service)
                    .addParameter("device", device)
                    .executeAndFetchFirst(Target.class);
        }
    }

    public boolean update(final Target target) {
        return write(() -> {
            try (final var connection = database.open()) {
                return connection
                                .createQuery("update target set token=:token where device=:device")
                                .bind(target)
                                .executeUpdate()
                                .getResult()
                        == 1;
            }
        });
    }

    public boolean delete(final Service service, final String device) {
        return write(() -> {
            try (final var connection = database.open()) {
                return connection
                                .createQuery(
                                        "delete from target where device=:device and"
                                                + " service=:service")
                                .addParameter("device", device)
                                .addParameter("service", service)
                                .executeUpdate()
                                .getResult()
                        == 1;
            }
        });
    }
}
