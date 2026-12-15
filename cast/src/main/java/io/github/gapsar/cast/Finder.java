package io.github.gapsar.cast;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceListener;

// looks for AirPlay receivers on every local network, the phone's own hotspot included
final class Finder {
  interface Callback {
    void onFound(String name, String host, int port);

    void onDone();
  }

  private static final int SCAN_MS = 6000;
  // mirroring can live on another port than the one _airplay advertises
  private static final Map<String, Integer> raopPorts = new ConcurrentHashMap<>();

  static int raopPort(String host) {
    Integer port = raopPorts.get(host);
    return port == null ? 0 : port;
  }

  static void scan(Context context, Callback callback) {
    Handler main = new Handler(Looper.getMainLooper());
    WifiManager wifi =
        (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
    new Thread(
            () -> {
              // without this lock many phones drop the replies while on battery
              WifiManager.MulticastLock lock = wifi.createMulticastLock("cast-scan");
              lock.setReferenceCounted(false);
              lock.acquire();
              List<JmDNS> scanners = new ArrayList<>();
              try {
                for (InetAddress address : localAddresses()) {
                  try {
                    JmDNS dns = JmDNS.create(address);
                    scanners.add(dns);
                    listen(dns, "_raop._tcp.local.", (n, h, p) -> raopPorts.put(h, p));
                    listen(
                        dns,
                        "_airplay._tcp.local.",
                        (n, h, p) -> main.post(() -> callback.onFound(n, h, p)));
                    CastLog.add("scanning from " + address.getHostAddress());
                  } catch (IOException e) {
                    CastLog.add("cannot scan from " + address.getHostAddress() + ": " + e);
                  }
                }
                if (scanners.isEmpty()) {
                  CastLog.add("no local network");
                } else {
                  Thread.sleep(SCAN_MS);
                }
              } catch (InterruptedException | IOException e) {
                CastLog.add("scan failed: " + e);
              } finally {
                for (JmDNS dns : scanners) {
                  try {
                    dns.close();
                  } catch (IOException ignored) {
                  }
                }
                lock.release();
                main.post(callback::onDone);
              }
            },
            "finder")
        .start();
  }

  private interface Resolved {
    void accept(String name, String host, int port);
  }

  private static void listen(JmDNS dns, String type, Resolved resolved) {
    dns.addServiceListener(
        type,
        new ServiceListener() {
          @Override
          public void serviceAdded(ServiceEvent event) {
            dns.requestServiceInfo(event.getType(), event.getName(), 3000);
          }

          @Override
          public void serviceResolved(ServiceEvent event) {
            for (InetAddress a : event.getInfo().getInetAddresses()) {
              if (a instanceof Inet4Address) {
                resolved.accept(event.getName(), a.getHostAddress(), event.getInfo().getPort());
                return;
              }
            }
          }

          @Override
          public void serviceRemoved(ServiceEvent event) {}
        });
  }

  private static List<InetAddress> localAddresses() throws IOException {
    List<InetAddress> out = new ArrayList<>();
    for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      // point-to-point covers mobile data and vpn
      if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint() || !ni.supportsMulticast()) continue;
      if (ni.getName().startsWith("rmnet") || ni.getName().startsWith("dummy")) continue;
      for (InetAddress a : Collections.list(ni.getInetAddresses())) {
        if (a instanceof Inet4Address) out.add(a);
      }
    }
    return out;
  }

  private Finder() {}
}
