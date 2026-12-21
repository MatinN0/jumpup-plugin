package com.android.vending.billing;

import android.os.Bundle;

// Standard in-app billing v3 interface. Myket implements the same interface
// as Google Play (see https://myket.ir/kb/pages/in-app-purchase-implementation-steps/).
interface IInAppBillingService {
    int isBillingSupported(int apiVersion, String packageName, String type);
    Bundle getSkuDetails(int apiVersion, String packageName, String type, in Bundle skusBundle);
    Bundle getBuyIntent(int apiVersion, String packageName, String sku, String type, String developerPayload);
    Bundle getPurchases(int apiVersion, String packageName, String type, String continuationToken);
    int consumePurchase(int apiVersion, String packageName, String purchaseToken);
}
