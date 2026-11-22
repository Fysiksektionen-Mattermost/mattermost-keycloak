package se.fysiksektionen.keycloak;

import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

final class SheetsSyncEventListener implements EventListenerProvider {
    private final KeycloakSession session;
    private final Runnable requestSync;

    SheetsSyncEventListener(KeycloakSession session, Runnable requestSync) {
        this.session = session;
        this.requestSync = requestSync;
    }

    @Override
    public void onEvent(Event event) {
        if (event.getType() == EventType.REGISTER && event.getUserId() != null
                && event.getError() == null && isMattermost(event.getRealmId())) {
            afterCommit();
        }
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        if (event.getOperationType() == OperationType.CREATE && event.getResourceType() == ResourceType.USER
                && event.getError() == null && isMattermost(event.getRealmId())) {
            afterCommit();
        }
    }

    private boolean isMattermost(String realmId) {
        RealmModel realm = realmId == null ? null : session.realms().getRealm(realmId);
        return realm != null && "mattermost".equals(realm.getName());
    }

    private void afterCommit() {
        session.getTransactionManager().enlistAfterCompletion(new AbstractKeycloakTransaction() {
            @Override
            protected void commitImpl() {
                requestSync.run();
            }

            @Override
            protected void rollbackImpl() {
            }
        });
    }

    @Override
    public void close() {
    }
}
