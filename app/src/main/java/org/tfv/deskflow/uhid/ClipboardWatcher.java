package org.tfv.deskflow.uhid;

import android.content.ClipData;
import android.content.ClipDescription;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PersistableBundle;
import android.os.RemoteException;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

/**
 * Reports text copied on the device to the app, from the shell helper process.
 *
 * <p>Android only lets the focused app and the default keyboard read the clipboard, so the app
 * can't see copies while another keyboard is the default. The shell user holds
 * READ_CLIPBOARD_IN_BACKGROUND.
 *
 * <p>Messages on stdout: {@code [type:u8][len:i32][payload]}. Clips marked sensitive and clips the
 * app itself set from the server are never written. Clip contents must not be logged.
 */
final class ClipboardWatcher {
  private static final String SHELL_PACKAGE = "com.android.shell";

  private final DataOutputStream out;
  private Object clipboard;
  private long lastTimestamp = -1;

  ClipboardWatcher(DataOutputStream out) {
    this.out = out;
  }

  /** Starts listening. The clip already on the clipboard is not reported. */
  void start() throws Exception {
    IBinder service =
        (IBinder)
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class)
                .invoke(null, "clipboard");
    clipboard =
        Class.forName("android.content.IClipboard$Stub")
            .getMethod("asInterface", IBinder.class)
            .invoke(null, service);

    // IOnPrimaryClipChangedListener is hidden, so its Stub can't be subclassed here. It has a
    // single oneway method without arguments: dispatchPrimaryClipChanged().
    Binder binder =
        new Binder() {
          @Override
          protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
              throws RemoteException {
            if (code != IBinder.FIRST_CALL_TRANSACTION) {
              return super.onTransact(code, data, reply, flags);
            }
            onChanged();
            return true;
          }
        };
    Class<?> listenerClass = Class.forName("android.content.IOnPrimaryClipChangedListener");
    Object listener =
        Proxy.newProxyInstance(
            ClipboardWatcher.class.getClassLoader(),
            new Class<?>[] {listenerClass},
            (proxy, method, args) -> method.getName().equals("asBinder") ? binder : null);
    call("addPrimaryClipChangedListener", listener);
    write(UhidMain.OUT_CLIPBOARD_READY, new byte[0]);
  }

  private synchronized void onChanged() {
    try {
      ClipData clip = (ClipData) call("getPrimaryClip", null);
      if (clip == null || clip.getItemCount() == 0) return;
      ClipDescription description = clip.getDescription();
      // Android can announce one copy twice (seen on Android 16); the timestamp is set per copy.
      if (description.getTimestamp() == lastTimestamp) return;
      lastTimestamp = description.getTimestamp();
      CharSequence label = description.getLabel();
      // Don't echo a clip received from the server back to it.
      if (label != null && UhidMain.INBOUND_CLIP_LABEL.contentEquals(label)) return;
      // Password managers mark their clips sensitive; never relay those.
      PersistableBundle extras = description.getExtras();
      if (extras != null && extras.getBoolean(UhidMain.EXTRA_IS_SENSITIVE, false)) return;
      CharSequence text = clip.getItemAt(0).getText();
      if (text == null || text.toString().trim().isEmpty()) return;
      byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
      if (bytes.length > UhidMain.MAX_CLIPBOARD_BYTES) {
        UhidMain.log("clip too large: " + bytes.length + " bytes");
        return;
      }
      write(UhidMain.OUT_CLIPBOARD_TEXT, bytes);
    } catch (Throwable err) {
      UhidMain.log("reading clipboard failed: " + err);
    }
  }

  private synchronized void write(int type, byte[] payload) throws IOException {
    out.writeByte(type);
    out.writeInt(payload.length);
    out.write(payload);
    out.flush();
  }

  /**
   * Calls an IClipboard method. Its parameters vary between Android versions (attribution tag,
   * device id), so they are filled in by type.
   */
  private Object call(String name, Object listener) throws Exception {
    for (Method method : Class.forName("android.content.IClipboard").getMethods()) {
      if (!method.getName().equals(name)) continue;
      Class<?>[] types = method.getParameterTypes();
      Object[] args = new Object[types.length];
      boolean packageSet = false;
      for (int i = 0; i < types.length; i++) {
        if (types[i] == String.class) {
          args[i] = packageSet ? null : SHELL_PACKAGE; // then the attribution tag
          packageSet = true;
        } else if (types[i] == int.class) {
          args[i] = 0; // user id, default device id
        } else if (types[i] == boolean.class) {
          args[i] = false;
        } else {
          args[i] = listener;
        }
      }
      try {
        return method.invoke(clipboard, args);
      } catch (InvocationTargetException err) {
        if (err.getCause() instanceof Exception) throw (Exception) err.getCause();
        throw err;
      }
    }
    throw new NoSuchMethodException("IClipboard." + name);
  }
}
