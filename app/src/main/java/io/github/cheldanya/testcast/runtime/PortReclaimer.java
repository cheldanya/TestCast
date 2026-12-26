package io.github.cheldanya.testcast.runtime;

import android.util.Log;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Best-effort recovery for the receiver's three fixed ports.
 * Only third-party package processes are eligible; system processes and this
 * application are deliberately excluded. Root is requested only after bind fails.
 */
public final class PortReclaimer {
    private static final String TAG = "TestCast/PortReclaimer";
    private static final String ALLOWED_PORTS = " 8008 8009 1900 ";

    private PortReclaimer() { }

    public static boolean reclaimTcp(int port) {
        return reclaim(port, false);
    }

    public static boolean reclaimUdp(int port) {
        return reclaim(port, true);
    }

    private static boolean reclaim(int port, boolean udp) {
        if (!ALLOWED_PORTS.contains(" " + port + " ")) {
            Log.e(TAG, "Refusing to reclaim unapproved port " + port);
            return false;
        }

        Process process = null;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = null;
        try {
            process = new ProcessBuilder("su", "-c", buildScript(port, udp))
                    .redirectErrorStream(true).start();
            final InputStream stream = process.getInputStream();
            final ByteArrayOutputStream target = output;
            reader = new Thread(() -> copy(stream, target), "TestCast-PortReclaimer-IO");
            reader.setDaemon(true);
            reader.start();

            if (!waitForProcess(process, 7_000L)) {
                process.destroy();
                Log.e(TAG, "Root port-reclaim command timed out for " + port);
                return false;
            }
            if (reader != null) reader.join(500);
            String result = output.toString(StandardCharsets.UTF_8.name()).trim();
            Log.i(TAG, "Port " + port + " reclaim result: "
                    + (result.isEmpty() ? "no output" : result));
            return process.exitValue() == 0 && result.contains("RECLAIMED");
        } catch (Exception error) {
            Log.w(TAG, "Cannot reclaim port " + port
                    + " (root may be unavailable)", error);
            return false;
        } finally {
            if (process != null) {
                try { process.getInputStream().close(); } catch (Exception ignored) { }
                try { process.getOutputStream().close(); } catch (Exception ignored) { }
                try { process.getErrorStream().close(); } catch (Exception ignored) { }
            }
        }
    }

    /** Poll exitValue instead of Process.waitFor(timeout), added in API 26. */
    private static boolean waitForProcess(Process process, long timeoutMs)
            throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                process.exitValue();
                return true;
            } catch (IllegalThreadStateException stillRunning) {
                Thread.sleep(50L);
            }
        }
        try {
            process.exitValue();
            return true;
        } catch (IllegalThreadStateException stillRunning) {
            return false;
        }
    }

    private static String buildScript(int port, boolean udp) {
        String stateFilter = udp ? "" : "[ \"$STATE\" = '0A' ] || continue";
        String protocol = udp ? "UDP" : "TCP";
        String script = """
                PORT=@PORT@
                PORT_HEX=$(printf '%04X' "$PORT")
                SELF_PID=@SELF_PID@
                TABLES='@TABLES@'
                THIRD_UIDS=$(pm list packages -3 -U 2>/dev/null | sed 's/^.*uid://' | tr '\\n' ' ')
                [ -n "$THIRD_UIDS" ] || { echo NO_THIRD_PARTY_UIDS; exit 0; }
                INODES=''
                for TABLE in $TABLES; do
                  [ -r "$TABLE" ] || continue
                  while read SL LOCAL REMOTE STATE QUEUES TIMER RETR SOCK_UID TIMEOUT INODE REST; do
                    [ "$SL" = 'sl' ] && continue
                    [ -n "$INODE" ] || continue
                    LOCAL_PORT=$(echo "$LOCAL" | sed 's/.*://')
                    [ "$LOCAL_PORT" = "$PORT_HEX" ] || continue
                    @STATE_FILTER@
                    INODES="$INODES $INODE"
                  done < "$TABLE"
                done
                [ -n "$INODES" ] || { echo SOCKET_NOT_FOUND; exit 0; }
                KILLED=0
                SEEN=' '
                for INODE in $INODES; do
                  for FD in /proc/[0-9]*/fd/*; do
                    TARGET=$(readlink "$FD" 2>/dev/null) || continue
                    [ "$TARGET" = "socket:[$INODE]" ] || continue
                    PID=$(echo "$FD" | cut -d/ -f3)
                    [ "$PID" != "$SELF_PID" ] || continue
                    case "$SEEN" in *" $PID "*) continue ;; esac
                    [ -r "/proc/$PID/status" ] || continue
                    OWNER_UID=$(awk '/^Uid:/{print $2; exit}' "/proc/$PID/status")
                    case " $THIRD_UIDS " in *" $OWNER_UID "*) ;; *) continue ;; esac
                    CMD=$(tr '\\000' ' ' < "/proc/$PID/cmdline" 2>/dev/null)
                    case "$CMD" in com.android.*|android.*|system_server|zygote*) continue ;; esac
                    SEEN="$SEEN$PID "
                    echo "TERMINATING @PROTO@ port=$PORT pid=$PID uid=$OWNER_UID cmd=$CMD"
                    kill -TERM "$PID" 2>/dev/null || continue
                    KILLED=$((KILLED + 1))
                  done
                done
                sleep 1
                for PID in $SEEN; do
                  STILL_OWNS=0
                  [ -d "/proc/$PID" ] || continue
                  OWNER_UID=$(awk '/^Uid:/{print $2; exit}' "/proc/$PID/status" 2>/dev/null)
                  case " $THIRD_UIDS " in *" $OWNER_UID "*) ;; *) continue ;; esac
                  for FD in /proc/$PID/fd/*; do
                    TARGET=$(readlink "$FD" 2>/dev/null) || continue
                    for INODE in $INODES; do
                      [ "$TARGET" = "socket:[$INODE]" ] && STILL_OWNS=1
                    done
                  done
                  [ "$STILL_OWNS" -eq 1 ] && kill -KILL "$PID" 2>/dev/null
                done
                [ "$KILLED" -gt 0 ] && echo RECLAIMED || echo NO_SAFE_OWNER
                """;
        String tables = udp ? "/proc/net/udp /proc/net/udp6"
                : "/proc/net/tcp /proc/net/tcp6";
        return script.replace("@PORT@", String.valueOf(port))
                .replace("@SELF_PID@", String.valueOf(android.os.Process.myPid()))
                .replace("@TABLES@", tables)
                .replace("@STATE_FILTER@", stateFilter)
                .replace("@PROTO@", protocol);
    }

    private static void copy(InputStream input, ByteArrayOutputStream output) {
        byte[] buffer = new byte[1024];
        try {
            int read;
            while ((read = input.read(buffer)) >= 0) output.write(buffer, 0, read);
        } catch (Exception ignored) { }
    }
}
