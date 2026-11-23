package se.fysiksektionen.keycloak;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.KeycloakModelUtils;

public final class SheetsSyncEventListenerFactory implements EventListenerProviderFactory {
    private static final Logger LOG = Logger.getLogger(SheetsSyncEventListenerFactory.class);
    private static final String REALM = "mattermost";
    private volatile SheetsSyncScheduler scheduler;

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new SheetsSyncEventListener(session, this::requestSync);
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        String spreadsheetId = System.getenv("SHEETS_SPREADSHEET_ID");
        String sheetId = System.getenv("SHEETS_SHEET_ID");
        String credentials = System.getenv("SHEETS_SERVICE_ACCOUNT_FILE");
        if (blank(spreadsheetId) && blank(sheetId) && blank(credentials)) {
            return;
        }
        if (blank(spreadsheetId) || !spreadsheetId.matches("[a-zA-Z0-9_-]+")
                || blank(sheetId) || !sheetId.matches("\\d+") || blank(credentials)) {
            LOG.error("Google Sheets sync is disabled: incomplete or invalid configuration");
            return;
        }
        int numericSheetId = Integer.parseInt(sheetId);
        scheduler = new SheetsSyncScheduler(
                () -> sync(factory, spreadsheetId, numericSheetId, credentials), Duration.ofMinutes(10));
        scheduler.start();
    }

    private void sync(KeycloakSessionFactory factory, String spreadsheetId, int sheetId, String credentials) {
        try {
            List<List<String>> rows = KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> {
                RealmModel realm = session.realms().getRealmByName(REALM);
                if (realm == null) {
                    LOG.error("Google Sheets sync failed: mattermost realm not found");
                    throw new IllegalStateException("Mattermost realm not found");
                }
                session.getContext().setRealm(realm);
                try (Stream<UserModel> users = session.users().searchForUserStream(
                        realm, Map.of(UserModel.INCLUDE_SERVICE_ACCOUNT, "true"))) {
                    return SheetsSync.rows(users);
                } catch (java.io.IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            new SheetsSync().write(spreadsheetId, sheetId, credentials, rows);
            LOG.infof("Google Sheets sync completed: %d users", rows.size() - 1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.error("Google Sheets sync was interrupted");
        } catch (SheetsSync.SyncException e) {
            LOG.errorf("Google Sheets sync failed: %s", e.getMessage());
        } catch (Exception e) {
            LOG.errorf("Google Sheets sync failed (%s)", e.getClass().getSimpleName());
        }
    }

    private void requestSync() {
        if (scheduler != null) {
            scheduler.requestSync();
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.close();
        }
    }

    @Override
    public String getId() {
        return "sheets-sync";
    }
}
