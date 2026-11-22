package se.fysiksektionen.keycloak;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;

class SheetsSyncEventListenerTest {
    @Test
    void onlyCommittedMattermostCreationsRequestRefresh() {
        List<KeycloakTransaction> transactions = new ArrayList<>();
        AtomicInteger requests = new AtomicInteger();
        RealmModel mattermost = proxy(RealmModel.class, (method, args) -> "getName".equals(method) ? "mattermost" : null);
        RealmModel other = proxy(RealmModel.class, (method, args) -> "getName".equals(method) ? "other" : null);
        RealmProvider realms = proxy(RealmProvider.class, (method, args) ->
                "getRealm".equals(method) ? ("mattermost-id".equals(args[0]) ? mattermost : other) : null);
        KeycloakTransactionManager manager = proxy(KeycloakTransactionManager.class, (method, args) -> {
            if ("enlistAfterCompletion".equals(method)) {
                KeycloakTransaction transaction = (KeycloakTransaction) args[0];
                transaction.begin();
                transactions.add(transaction);
            }
            return null;
        });
        KeycloakSession session = proxy(KeycloakSession.class, (method, args) -> switch (method) {
            case "realms" -> realms;
            case "getTransactionManager" -> manager;
            default -> null;
        });
        SheetsSyncEventListener listener = new SheetsSyncEventListener(session, requests::incrementAndGet);
        Event registration = new Event();
        registration.setType(EventType.REGISTER);
        registration.setRealmId("mattermost-id");
        registration.setUserId("id");
        listener.onEvent(registration);
        assertEquals(0, requests.get());
        transactions.remove(0).rollback();
        assertEquals(0, requests.get());
        listener.onEvent(registration);
        transactions.remove(0).commit();
        assertEquals(1, requests.get());

        AdminEvent creation = new AdminEvent();
        creation.setRealmId("mattermost-id");
        creation.setOperationType(OperationType.CREATE);
        creation.setResourceType(ResourceType.USER);
        listener.onEvent(creation, false);
        transactions.remove(0).commit();
        assertEquals(2, requests.get());

        registration.setRealmId("other-id");
        listener.onEvent(registration);
        creation.setOperationType(OperationType.UPDATE);
        listener.onEvent(creation, false);
        creation.setOperationType(OperationType.CREATE);
        creation.setError("error");
        listener.onEvent(creation, false);
        assertEquals(0, transactions.size());
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Invocation invocation) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> invocation.invoke(method.getName(), args));
    }

    private interface Invocation {
        Object invoke(String method, Object[] args);
    }
}
