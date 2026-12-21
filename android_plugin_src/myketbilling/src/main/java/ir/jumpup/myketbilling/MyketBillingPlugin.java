package ir.jumpup.myketbilling;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Base64;
import android.util.Log;

import com.android.vending.billing.IInAppBillingService;

import org.godotengine.godot.Godot;
import org.godotengine.godot.plugin.GodotPlugin;
import org.godotengine.godot.plugin.SignalInfo;
import org.godotengine.godot.plugin.UsedByGodot;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Myket in-app billing (IAB v3) for Godot 4 (Android plugin v2).
 *
 * Methods called from GDScript (PaymentManager):
 *   connect_billing(rsa_key), purchase(sku, payload), consume(token), query_owned()
 * Signals sent to GDScript:
 *   billing_ready(bool), purchase_succeeded(sku, token), purchase_failed(sku, code, message),
 *   purchase_cancelled(sku), owned_purchases(json)
 *
 * A purchase is reported as succeeded ONLY after the RSA signature given by Myket
 * has been verified with the public key from the Myket developer panel.
 */
public class MyketBillingPlugin extends GodotPlugin {

    private static final String TAG = "MyketBilling";
    private static final String MYKET_PACKAGE = "ir.mservices.market";
    private static final String MYKET_BIND_ACTION = "ir.mservices.market.InAppBillingService.BIND";
    private static final int API_VERSION = 3;
    private static final String ITEM_TYPE_INAPP = "inapp";
    private static final int REQUEST_CODE_PURCHASE = 24731;

    // Response codes (same as Google Play billing v3)
    private static final int RESULT_OK_CODE = 0;
    private static final int RESULT_USER_CANCELED = 1;
    private static final int RESULT_ITEM_ALREADY_OWNED = 7;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();

    private IInAppBillingService service;
    private boolean bound = false;
    private boolean ready = false;
    private String rsaPublicKey = "";

    private String pendingSku = null;
    private String pendingPayload = null;

    public MyketBillingPlugin(Godot godot) {
        super(godot);
    }

    @Override
    public String getPluginName() {
        return "MyketBilling";
    }

    @Override
    public Set<SignalInfo> getPluginSignals() {
        Set<SignalInfo> signals = new HashSet<>();
        signals.add(new SignalInfo("billing_ready", Boolean.class));
        signals.add(new SignalInfo("purchase_succeeded", String.class, String.class));
        signals.add(new SignalInfo("purchase_failed", String.class, Integer.class, String.class));
        signals.add(new SignalInfo("purchase_cancelled", String.class));
        signals.add(new SignalInfo("owned_purchases", String.class));
        return signals;
    }

    // ------------------------------------------------------------
    // Connection
    // ------------------------------------------------------------

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IInAppBillingService.Stub.asInterface(binder);
            executor.execute(() -> {
                boolean supported = false;
                try {
                    Activity activity = getActivity();
                    if (activity != null && service != null) {
                        int code = service.isBillingSupported(API_VERSION, activity.getPackageName(), ITEM_TYPE_INAPP);
                        supported = (code == RESULT_OK_CODE);
                        Log.i(TAG, "isBillingSupported -> " + code);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "isBillingSupported failed", e);
                }
                ready = supported;
                emitSignal("billing_ready", supported);
            });
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            ready = false;
        }
    };

    @UsedByGodot
    public void connect_billing(String rsaKey) {
        rsaPublicKey = rsaKey == null ? "" : rsaKey.trim();
        synchronized (lock) {
            if (ready && service != null) {
                emitSignal("billing_ready", true);
                return;
            }
            if (bound) {
                return;
            }
            Activity activity = getActivity();
            if (activity == null) {
                emitSignal("billing_ready", false);
                return;
            }
            try {
                Intent intent = new Intent(MYKET_BIND_ACTION);
                intent.setPackage(MYKET_PACKAGE);
                bound = activity.bindService(intent, connection, Context.BIND_AUTO_CREATE);
                if (!bound) {
                    Log.w(TAG, "Could not bind to Myket (is Myket installed?)");
                    emitSignal("billing_ready", false);
                }
            } catch (Exception e) {
                Log.e(TAG, "bindService failed", e);
                bound = false;
                emitSignal("billing_ready", false);
            }
        }
    }

    @Override
    public void onMainDestroy() {
        super.onMainDestroy();
        synchronized (lock) {
            if (bound) {
                try {
                    Activity activity = getActivity();
                    if (activity != null) {
                        activity.unbindService(connection);
                    }
                } catch (Exception ignored) {
                }
            }
            bound = false;
            ready = false;
            service = null;
        }
        executor.shutdown();
    }

    // ------------------------------------------------------------
    // Purchase
    // ------------------------------------------------------------

    @UsedByGodot
    public void purchase(final String sku, final String payload) {
        executor.execute(() -> {
            final Activity activity = getActivity();
            if (!ready || service == null || activity == null) {
                emitSignal("purchase_failed", sku, -1, "billing not ready");
                return;
            }
            try {
                Bundle buy = service.getBuyIntent(API_VERSION, activity.getPackageName(), sku, ITEM_TYPE_INAPP, payload);
                int code = buy.getInt("RESPONSE_CODE", -1);
                if (code == RESULT_ITEM_ALREADY_OWNED) {
                    // Paid earlier but never consumed: give it to the game now.
                    queryOwnedInternal();
                    emitSignal("purchase_failed", sku, code, "item already owned");
                    return;
                }
                if (code != RESULT_OK_CODE) {
                    emitSignal("purchase_failed", sku, code, "getBuyIntent failed");
                    return;
                }
                @SuppressWarnings("deprecation")
                final PendingIntent pendingIntent = (PendingIntent) buy.getParcelable("BUY_INTENT");
                if (pendingIntent == null) {
                    emitSignal("purchase_failed", sku, -2, "no buy intent");
                    return;
                }
                pendingSku = sku;
                pendingPayload = payload;
                activity.runOnUiThread(() -> {
                    try {
                        activity.startIntentSenderForResult(
                                pendingIntent.getIntentSender(), REQUEST_CODE_PURCHASE, new Intent(), 0, 0, 0);
                    } catch (Exception e) {
                        Log.e(TAG, "startIntentSenderForResult failed", e);
                        pendingSku = null;
                        pendingPayload = null;
                        emitSignal("purchase_failed", sku, -3, "could not open payment screen");
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "purchase failed", e);
                emitSignal("purchase_failed", sku, -4, String.valueOf(e.getMessage()));
            }
        });
    }

    @Override
    public void onMainActivityResult(int requestCode, int resultCode, Intent data) {
        super.onMainActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CODE_PURCHASE) {
            return;
        }
        final String sku = pendingSku;
        final String payload = pendingPayload;
        pendingSku = null;
        pendingPayload = null;
        if (sku == null) {
            return;
        }

        final int responseCode = (data == null) ? -1 : data.getIntExtra("RESPONSE_CODE", -1);
        final String purchaseData = (data == null) ? null : data.getStringExtra("INAPP_PURCHASE_DATA");
        final String signature = (data == null) ? null : data.getStringExtra("INAPP_DATA_SIGNATURE");

        executor.execute(() -> {
            if (responseCode == RESULT_USER_CANCELED || (resultCode != Activity.RESULT_OK && responseCode != RESULT_OK_CODE)) {
                emitSignal("purchase_cancelled", sku);
                return;
            }
            if (resultCode != Activity.RESULT_OK || responseCode != RESULT_OK_CODE || purchaseData == null || signature == null) {
                emitSignal("purchase_failed", sku, responseCode, "purchase not completed");
                return;
            }
            if (!verifySignature(purchaseData, signature)) {
                Log.e(TAG, "Signature check FAILED - purchase rejected");
                emitSignal("purchase_failed", sku, -10, "signature verification failed");
                return;
            }
            try {
                JSONObject json = new JSONObject(purchaseData);
                String productId = json.optString("productId", "");
                String token = json.optString("purchaseToken", "");
                String packageName = json.optString("packageName", "");
                int state = json.optInt("purchaseState", 0);
                String returnedPayload = json.optString("developerPayload", "");

                Activity activity = getActivity();
                boolean packageOk = activity == null || packageName.isEmpty() || packageName.equals(activity.getPackageName());
                boolean payloadOk = returnedPayload.isEmpty() || payload == null || payload.isEmpty() || returnedPayload.equals(payload);

                if (!productId.equals(sku) || token.isEmpty() || state != 0 || !packageOk || !payloadOk) {
                    emitSignal("purchase_failed", sku, -11, "purchase data mismatch");
                    return;
                }
                emitSignal("purchase_succeeded", sku, token);
            } catch (Exception e) {
                Log.e(TAG, "purchase data parse failed", e);
                emitSignal("purchase_failed", sku, -12, "bad purchase data");
            }
        });
    }

    // ------------------------------------------------------------
    // Consume / restore
    // ------------------------------------------------------------

    @UsedByGodot
    public void consume(final String purchaseToken) {
        executor.execute(() -> {
            Activity activity = getActivity();
            if (!ready || service == null || activity == null || purchaseToken == null || purchaseToken.isEmpty()) {
                return;
            }
            try {
                int code = service.consumePurchase(API_VERSION, activity.getPackageName(), purchaseToken);
                Log.i(TAG, "consumePurchase -> " + code);
            } catch (Exception e) {
                Log.e(TAG, "consumePurchase failed", e);
            }
        });
    }

    @UsedByGodot
    public void query_owned() {
        executor.execute(this::queryOwnedInternal);
    }

    private void queryOwnedInternal() {
        Activity activity = getActivity();
        if (!ready || service == null || activity == null) {
            return;
        }
        try {
            JSONArray result = new JSONArray();
            String continuation = null;
            do {
                Bundle owned = service.getPurchases(API_VERSION, activity.getPackageName(), ITEM_TYPE_INAPP, continuation);
                if (owned.getInt("RESPONSE_CODE", -1) != RESULT_OK_CODE) {
                    break;
                }
                ArrayList<String> dataList = owned.getStringArrayList("INAPP_PURCHASE_DATA_LIST");
                ArrayList<String> sigList = owned.getStringArrayList("INAPP_DATA_SIGNATURE_LIST");
                if (dataList != null && sigList != null) {
                    for (int i = 0; i < dataList.size() && i < sigList.size(); i++) {
                        String data = dataList.get(i);
                        if (!verifySignature(data, sigList.get(i))) {
                            Log.w(TAG, "Owned purchase with bad signature ignored");
                            continue;
                        }
                        JSONObject json = new JSONObject(data);
                        if (json.optInt("purchaseState", 0) != 0) {
                            continue;
                        }
                        JSONObject item = new JSONObject();
                        item.put("sku", json.optString("productId", ""));
                        item.put("token", json.optString("purchaseToken", ""));
                        result.put(item);
                    }
                }
                continuation = owned.getString("INAPP_CONTINUATION_TOKEN");
            } while (continuation != null);
            emitSignal("owned_purchases", result.toString());
        } catch (Exception e) {
            Log.e(TAG, "query_owned failed", e);
        }
    }

    // ------------------------------------------------------------
    // RSA signature check (key from the Myket developer panel)
    // ------------------------------------------------------------

    private boolean verifySignature(String signedData, String signature) {
        if (rsaPublicKey.isEmpty() || rsaPublicKey.startsWith("PUT_YOUR")) {
            Log.e(TAG, "MYKET_RSA_PUBLIC_KEY is not set in payment_manager.gd");
            return false;
        }
        try {
            byte[] keyBytes = Base64.decode(rsaPublicKey, Base64.DEFAULT);
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
            Signature verifier = Signature.getInstance("SHA1withRSA");
            verifier.initVerify(key);
            verifier.update(signedData.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.decode(signature, Base64.DEFAULT));
        } catch (Exception e) {
            Log.e(TAG, "verifySignature error", e);
            return false;
        }
    }
}
