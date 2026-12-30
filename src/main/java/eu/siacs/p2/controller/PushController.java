package eu.siacs.p2.controller;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import eu.siacs.p2.*;
import eu.siacs.p2.persistance.TargetStore;
import eu.siacs.p2.pojo.Service;
import eu.siacs.p2.pojo.Target;
import eu.siacs.p2.xmpp.extensions.push.Notification;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rocks.xmpp.addr.Jid;
import rocks.xmpp.core.session.XmppSession;
import rocks.xmpp.core.stanza.model.IQ;
import rocks.xmpp.core.stanza.model.errors.Condition;
import rocks.xmpp.extensions.commands.model.Command;
import rocks.xmpp.extensions.data.model.DataForm;
import rocks.xmpp.extensions.pubsub.model.Item;
import rocks.xmpp.extensions.pubsub.model.PubSub;
import rocks.xmpp.util.Strings;

public class PushController {

    private static final Logger LOGGER = LoggerFactory.getLogger(PushController.class);

    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    private final XmppSession xmppSession;

    public IQ commandHandler(final IQ iq) {
        final var command = iq.getExtension(Command.class);
        if (command == null) {
            return iq.createError(Condition.BAD_REQUEST);
        }
        final var action = command.getAction();
        final var node = command.getNode();
        if (Strings.isNullOrEmpty(node)
                || (action != Command.Action.COMPLETE && action != Command.Action.EXECUTE)) {
            return iq.createError(Condition.BAD_REQUEST);
        }
        final var nodeParts = Splitter.on('-').splitToList(node);
        if (nodeParts.size() != 3 || !nodeParts.get(1).equals("push")) {
            return iq.createError(Condition.BAD_REQUEST);
        }
        final var operation = nodeParts.getFirst();
        final Service service;
        try {
            service = Service.valueOf(nodeParts.getLast().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            return iq.createError(Condition.BAD_REQUEST);
        }
        final var optionalData =
                command.getPayloads().stream()
                        .filter(p -> p instanceof DataForm)
                        .map(p -> (DataForm) p)
                        .findFirst();
        if (optionalData.isEmpty()) {
            return iq.createError(Condition.BAD_REQUEST);
        }
        final var data = optionalData.get();
        return switch (operation) {
            case "register" -> {
                registerAsync(iq, service, data);
                yield null;
            }
            case "unregister" -> {
                unregisterAsync(iq, service, data);
                yield null;
            }
            default -> iq.createError(Condition.BAD_REQUEST);
        };
    }

    public IQ pubSubHandler(final IQ iq) {
        final var pubSub = iq.getExtension(PubSub.class);
        if (pubSub == null || iq.getType() != IQ.Type.SET) {
            return iq.createError(Condition.BAD_REQUEST);
        }
        final var publish = pubSub.getPublish();
        final var node = publish != null ? publish.getNode() : null;
        final var jid = iq.getFrom();
        final var publishOptions = pubSub.getPublishOptions();
        if (publishOptions == null) {
            return iq.createError(Condition.FORBIDDEN);
        }
        final var secret = publishOptions.findValue("secret");
        final var pushSummary = findPushSummary(publish);
        final boolean hasLastMessageBody =
                pushSummary != null
                        && !Strings.isNullOrEmpty(pushSummary.findValue("last-message-body"));
        if (Strings.isNullOrEmpty(node) || Strings.isNullOrEmpty(secret) || jid.isFullJid()) {
            return iq.createError(Condition.FORBIDDEN);
        }
        final var push = new Push(jid, node, secret, hasLastMessageBody);
        executePushAsync(iq, push);
        return null;
    }

    public PushController(final XmppSession xmppSession) {
        this.xmppSession = xmppSession;
    }

    private Future<Void> executePushAsync(final IQ iq, final Push push) {
        return virtualExecutor.submit(() -> {
            final IQ response;
            try {
                response = executePush(iq, push);
            } catch (final Throwable e) {
                LOGGER.error("Could not execute push for {}", push.jid, e);
                xmppSession.send(iq.createError(Condition.INTERNAL_SERVER_ERROR));
                return null;
            }
            return xmppSession.send(response).get();
        });
    }

    private IQ executePush(final IQ iq, final Push push) {
        final var domain = Jid.ofDomain(push.jid.getDomain());
        final var target = TargetStore.getInstance().find(domain, push.node);
        if (target == null) {
            LOGGER.info("item not found for {}", push.jid);
            return iq.createError(Condition.ITEM_NOT_FOUND);
        }
        if (!Objects.equals(push.secret, target.getSecret())) {
            LOGGER.info("secrets did not match for {}", push.jid);
            return iq.createError(Condition.FORBIDDEN);
        }
        final PushService pushService;
        try {
            pushService = PushServiceManager.getPushServiceInstance(target.getService());
        } catch (final IllegalStateException e) {
            LOGGER.error("Could not get push service instance", e);
            return iq.createError(Condition.INTERNAL_SERVER_ERROR);
        }
        try {
            if (pushService.push(target, push.hasLastMessageBody)) {
                return iq.createResult();
            } else {
                LOGGER.info("service unavailable for {}", push.jid);
                return iq.createError(Condition.RECIPIENT_UNAVAILABLE);
            }
        } catch (final TargetDeviceNotFoundException e) {
            return iq.createError(Condition.ITEM_NOT_FOUND);
        }
    }

    private static DataForm findPushSummary(final PubSub.Publish publish) {
        final Item item = publish == null ? null : publish.getItem();
        final Object payload = item == null ? null : item.getPayload();
        if (payload instanceof Notification) {
            return ((Notification) payload).getPushSummary();
        } else {
            return null;
        }
    }

    private Future<Void> registerAsync(final IQ iq, final Service service, final DataForm data) {
        return virtualExecutor.submit(() -> {
            final IQ response;
            try {
                response = register(iq, service, data);
            } catch (final Throwable e) {
                LOGGER.error("Could not register for {}", service, e);
                xmppSession.send(iq.createError(Condition.INTERNAL_SERVER_ERROR));
                return null;
            }
            return xmppSession.send(response).get();
        });
    }

    private Future<Void> unregisterAsync(final IQ iq, final Service service, final DataForm data) {
        return virtualExecutor.submit(() -> {
            final IQ response;
            try {
                response = unregister(iq, service, data);
            } catch (final Throwable e) {
                LOGGER.error("Could not unregister for {}", service, e);
                xmppSession.send(iq.createError(Condition.INTERNAL_SERVER_ERROR));
                return null;
            }
            return xmppSession.send(response).get();
        });
    }

    private IQ register(final IQ iq, final Service service, final DataForm data) {
        final var from = iq.getFrom().asBareJid();
        final var deviceId = data.findValue(service == Service.FCM ? "android-id" : "device-id");
        final var token = data.findValue("token");
        if (Strings.isNullOrEmpty(deviceId) || Strings.isNullOrEmpty(token)) {
            return iq.createError(Condition.BAD_REQUEST);
        }

        final String device = Utils.combineAndHash(from.toEscapedString(), deviceId);

        final Target target;
        final var existing = TargetStore.getInstance().find(service, device);
        if (existing != null) {
            target = existing;
            if (target.setToken(token)) {
                if (!TargetStore.getInstance().update(target)) {
                    return iq.createError(Condition.INTERNAL_SERVER_ERROR);
                }
            }
        } else {
            target = Target.create(service, from, deviceId, token);
            TargetStore.getInstance().create(target);
        }

        final var result =
                new Command(
                        String.format(
                                "register-push-%s", service.toString().toLowerCase(Locale.ROOT)),
                        String.valueOf(System.currentTimeMillis()),
                        Command.Status.COMPLETED,
                        null,
                        null,
                        Collections.singletonList(
                                createRegistryResponseDataForm(
                                        target.getNode(), target.getSecret())));
        return iq.createResult(result);
    }

    private static DataForm createRegistryResponseDataForm(final String node, final String secret) {
        final List<DataForm.Field> fields =
                new ImmutableList.Builder<DataForm.Field>()
                        .add(
                                DataForm.Field.builder()
                                        .var("jid")
                                        .value(P2.getConfiguration().jid())
                                        .build())
                        .add(DataForm.Field.builder().var("node").value(node).build())
                        .add(DataForm.Field.builder().var("secret").value(secret).build())
                        .build();
        return new DataForm(DataForm.Type.FORM, fields);
    }

    private IQ unregister(final IQ iq, final Service service, final DataForm data) {
        final var from = iq.getFrom().asBareJid();
        final var deviceId = data.findValue(service == Service.FCM ? "android-id" : "device-id");
        if (Strings.isNullOrEmpty(deviceId)) {
            return iq.createError(Condition.BAD_REQUEST);
        }
        final var device = Utils.combineAndHash(from.toEscapedString(), deviceId);
        final var success = TargetStore.getInstance().delete(service, device);
        if (success) {
            final var result =
                    new Command(
                            String.format(
                                    "unregister-push-%s",
                                    service.toString().toLowerCase(Locale.ROOT)),
                            String.valueOf(System.currentTimeMillis()),
                            Command.Status.COMPLETED,
                            null,
                            null,
                            null);
            return iq.createResult(result);
        } else {
            return iq.createError(Condition.ITEM_NOT_FOUND);
        }
    }

    public record Push(Jid jid, String node, String secret, boolean hasLastMessageBody) {}
}
