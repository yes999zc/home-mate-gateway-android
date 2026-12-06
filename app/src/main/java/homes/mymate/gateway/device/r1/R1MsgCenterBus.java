// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.device.r1;

import android.content.Context;
import android.os.Parcelable;
import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-reflection bridge to Phicomm R1's built-in {@code android.os.MessageDispatchManager}
 * ({@code context.getSystemService("msgcenter")}) and {@code android.os.ParcelableUtil}.
 *
 * Compiles cleanly against standard Android SDK with zero vendor JARs or stubs, and gracefully
 * becomes a no-op on non-R1 Android devices.
 */
public final class R1MsgCenterBus {

    private static final String TAG = "HomeMateR1Bus";

    public interface MsgListener {
        void onMessage(int what, int arg1, int arg2, Object unwrappedPayload);
    }

    private final Object lock = new Object();
    private Object dispatchManager;
    private Method sendMessageMethod;
    private Method registerReceiverMethod;
    private Method unregisterReceiverMethod;
    private Class<?> receiverInterface;
    private Class<?> parcelableUtilClass;
    private Method parcelableGetValueMethod;
    private final List<Object> registeredProxies = new ArrayList<Object>();
    private volatile boolean available = false;

    public R1MsgCenterBus() {
    }

    public boolean attach(Context context) {
        synchronized (lock) {
            if (available && dispatchManager != null) {
                return true;
            }
            try {
                // First fast-probe ServiceManager so non-R1 devices exit immediately
                Class<?> smClass = Class.forName("android.os.ServiceManager");
                Method getService = smClass.getMethod("getService", String.class);
                Object binder = getService.invoke(null, "msgcenter");
                if (binder == null) {
                    available = false;
                    return false;
                }

                if (context == null) {
                    available = false;
                    return false;
                }
                Object mgr = context.getApplicationContext().getSystemService("msgcenter");
                if (mgr == null) {
                    available = false;
                    return false;
                }

                Class<?> mgrClass = mgr.getClass();
                Method sendMethod = mgrClass.getMethod(
                        "sendMessage", int.class, int.class, int.class, Parcelable.class);
                Class<?> recvIface = Class.forName("android.os.MessageDispatchManager$MessageReceiver");
                Method regMethod = mgrClass.getMethod("registerMessageReceiver", recvIface, int.class);
                Method unregMethod = mgrClass.getMethod("unregisterMessageReceiver", recvIface);

                Class<?> puClass = null;
                Method puGetValue = null;
                try {
                    puClass = Class.forName("android.os.ParcelableUtil");
                    puGetValue = puClass.getMethod("getValue");
                } catch (Throwable ignored) {
                }

                this.dispatchManager = mgr;
                this.sendMessageMethod = sendMethod;
                this.receiverInterface = recvIface;
                this.registerReceiverMethod = regMethod;
                this.unregisterReceiverMethod = unregMethod;
                this.parcelableUtilClass = puClass;
                this.parcelableGetValueMethod = puGetValue;
                this.available = true;
                Log.i(TAG, "Attached to Phicomm R1 msgcenter (" + mgrClass.getName() + ")");
                return true;
            } catch (Throwable t) {
                available = false;
                dispatchManager = null;
                Log.d(TAG, "Phicomm R1 msgcenter unavailable: " + t.getMessage());
                return false;
            }
        }
    }

    public boolean isAvailable() {
        return available;
    }

    public boolean sendMessage(int what, int arg1, int arg2) {
        return sendMessage(what, arg1, arg2, null);
    }

    public boolean sendMessage(int what, int arg1, int arg2, Object rawValue) {
        Object mgr;
        Method sendMethod;
        synchronized (lock) {
            if (!available || dispatchManager == null || sendMessageMethod == null) {
                return false;
            }
            mgr = dispatchManager;
            sendMethod = sendMessageMethod;
        }
        try {
            Parcelable payload = wrapParcelable(rawValue);
            sendMethod.invoke(mgr, Integer.valueOf(what), Integer.valueOf(arg1), Integer.valueOf(arg2), payload);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "sendMessage(" + what + "," + arg1 + "," + arg2 + ") failed: " + t.getMessage());
            return false;
        }
    }

    public boolean registerReceiver(int domain, final MsgListener listener) {
        if (listener == null) {
            return false;
        }
        synchronized (lock) {
            if (!available || dispatchManager == null || receiverInterface == null || registerReceiverMethod == null) {
                return false;
            }
            try {
                Object proxy = Proxy.newProxyInstance(
                        receiverInterface.getClassLoader(),
                        new Class<?>[]{receiverInterface},
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object p, Method method, Object[] args) throws Throwable {
                                String name = method.getName();
                                if ("notifyMsg".equals(name) && args != null && args.length >= 4) {
                                    int what = ((Integer) args[0]).intValue();
                                    int arg1 = ((Integer) args[1]).intValue();
                                    int arg2 = ((Integer) args[2]).intValue();
                                    Object payload = unwrapParcelable(args[3]);
                                    try {
                                        listener.onMessage(what, arg1, arg2, payload);
                                    } catch (Throwable cbErr) {
                                        Log.w(TAG, "msgcenter listener error: " + cbErr.getMessage());
                                    }
                                    return null;
                                }
                                if ("equals".equals(name)) {
                                    return Boolean.valueOf(p == (args != null && args.length > 0 ? args[0] : null));
                                }
                                if ("hashCode".equals(name)) {
                                    return Integer.valueOf(System.identityHashCode(p));
                                }
                                if ("toString".equals(name)) {
                                    return "HomeMateR1MsgReceiver@" + System.identityHashCode(p);
                                }
                                return null;
                            }
                        });
                registerReceiverMethod.invoke(dispatchManager, proxy, Integer.valueOf(domain));
                registeredProxies.add(proxy);
                Log.i(TAG, "Registered msgcenter receiver for domain=" + domain);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "registerReceiver(domain=" + domain + ") failed: " + t.getMessage());
                return false;
            }
        }
    }

    public void detach() {
        synchronized (lock) {
            if (dispatchManager != null && unregisterReceiverMethod != null) {
                for (Object proxy : registeredProxies) {
                    try {
                        unregisterReceiverMethod.invoke(dispatchManager, proxy);
                    } catch (Throwable ignored) {
                    }
                }
            }
            registeredProxies.clear();
            dispatchManager = null;
            sendMessageMethod = null;
            registerReceiverMethod = null;
            unregisterReceiverMethod = null;
            available = false;
        }
    }

    private Parcelable wrapParcelable(Object rawValue) {
        if (rawValue == null) {
            return null;
        }
        if (rawValue instanceof Parcelable) {
            return (Parcelable) rawValue;
        }
        Class<?> pu = this.parcelableUtilClass;
        if (pu == null) {
            return null;
        }
        try {
            if (rawValue instanceof Integer) {
                Method m = pu.getMethod("obtain", int.class);
                return (Parcelable) m.invoke(null, rawValue);
            }
            if (rawValue instanceof Boolean) {
                Method m = pu.getMethod("obtain", boolean.class);
                return (Parcelable) m.invoke(null, rawValue);
            }
            if (rawValue instanceof String) {
                Method m = pu.getMethod("obtain", String.class);
                return (Parcelable) m.invoke(null, rawValue);
            }
        } catch (Throwable t) {
            Log.w(TAG, "ParcelableUtil.obtain failed for " + rawValue.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return null;
    }

    private Object unwrapParcelable(Object obj) {
        if (obj == null) {
            return null;
        }
        Method getVal = this.parcelableGetValueMethod;
        Class<?> pu = this.parcelableUtilClass;
        if (pu != null && getVal != null && pu.isInstance(obj)) {
            try {
                return getVal.invoke(obj);
            } catch (Throwable ignored) {
            }
        }
        return obj;
    }
}
