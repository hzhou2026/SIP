package common;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

public class FindMyIPv4 {
	public static void main(String[] args) throws SocketException, UnknownHostException {
		System.out.println(findMyIPv4Address().getHostAddress());
	}

	/**
	 * Devuelve la direccion IPv4 que otras maquinas pueden usar para contactar con
	 * esta (la que se pone en Via y Contact de los mensajes SIP). Asi UAs y proxy
	 * pueden ejecutarse en maquinas distintas.
	 * 
	 * Orden de seleccion:
	 * 1) Propiedad -Dsip.ip=x.x.x.x o variable de entorno SIP_IP (forzado manual).
	 * 2) Entre las interfaces activas y reales (se descartan loopback, link-local,
	 *    virtuales y de docker/VM), la que usa el sistema para salir a la red.
	 * 3) Si no se puede determinar esa, la primera direccion privada (site-local),
	 *    y si no, la primera candidata.
	 * 4) Si no hay candidatas, InetAddress.getLocalHost().
	 * 
	 * No lanza excepcion si hay varias interfaces: elige la mejor.
	 * 
	 * @return direccion IPv4 local
	 * @throws SocketException
	 * @throws UnknownHostException si no se encuentra ninguna direccion IPv4 valida
	 */
	public static Inet4Address findMyIPv4Address() throws SocketException, UnknownHostException {
		// 1) Forzado manual
		String forced = System.getProperty("sip.ip");
		if (forced == null || forced.isEmpty()) {
			forced = System.getenv("SIP_IP");
		}
		if (forced != null && !forced.isEmpty()) {
			InetAddress addr = InetAddress.getByName(forced);
			if (addr instanceof Inet4Address) {
				return (Inet4Address) addr;
			}
			throw new UnknownHostException("La IP forzada no es IPv4: " + forced);
		}

		// 2) Candidatas: interfaces reales y activas
		List<Inet4Address> candidates = new ArrayList<Inet4Address>();
		Enumeration<NetworkInterface> n = NetworkInterface.getNetworkInterfaces();
		while (n != null && n.hasMoreElements()) {
			NetworkInterface e = n.nextElement();
			if (!e.isUp() || e.isLoopback() || e.isVirtual() || isVirtualName(e.getName())) {
				continue;
			}
			Enumeration<InetAddress> a = e.getInetAddresses();
			while (a.hasMoreElements()) {
				InetAddress addr = a.nextElement();
				if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()
						&& !addr.isAnyLocalAddress()) {
					candidates.add((Inet4Address) addr);
				}
			}
		}

		if (candidates.size() == 1) {
			return candidates.get(0);
		}

		if (!candidates.isEmpty()) {
			// Varias: se prefiere la interfaz que usa el sistema para salir a la red
			Inet4Address outbound = findOutboundAddress();
			if (outbound != null && candidates.contains(outbound)) {
				return outbound;
			}
			// Si no, la primera privada (192.168.x.x, 10.x.x.x, 172.16-31.x.x)
			for (Inet4Address c : candidates) {
				if (c.isSiteLocalAddress()) {
					return c;
				}
			}
			return candidates.get(0);
		}

		// 4) Sin candidatas: ultimo recurso
		InetAddress local = InetAddress.getLocalHost();
		if (local instanceof Inet4Address) {
			return (Inet4Address) local;
		}
		throw new UnknownHostException("No se ha encontrado ninguna direccion IPv4 valida");
	}

	/**
	 * Direccion IPv4 a anunciar cuando se conoce el otro extremo (el proxy para un
	 * UA): la de la interfaz por la que el sistema llega a el. Si se ha forzado con
	 * sip.ip / SIP_IP, o el otro extremo es esta misma maquina por loopback, se usa
	 * el criterio general.
	 */
	public static Inet4Address findMyIPv4Address(String remoteHost) throws SocketException, UnknownHostException {
		String forced = System.getProperty("sip.ip", System.getenv("SIP_IP"));
		if (forced == null || forced.isEmpty()) {
			// connect() sobre UDP no envia nada: solo consulta la tabla de rutas
			try (DatagramSocket socket = new DatagramSocket()) {
				socket.connect(InetAddress.getByName(remoteHost), 5060);
				InetAddress addr = socket.getLocalAddress();
				if (addr instanceof Inet4Address && !addr.isAnyLocalAddress() && !addr.isLoopbackAddress()) {
					return (Inet4Address) addr;
				}
			} catch (java.io.UncheckedIOException e) {
				System.err.println("Sin ruta hacia " + remoteHost + ": " + e.getMessage());
			}
		}
		return findMyIPv4Address();
	}

	// Interfaces que no son de la red real (docker, VMs, tuneles...)
	private static boolean isVirtualName(String name) {
		String s = name.toLowerCase();
		return s.startsWith("docker") || s.startsWith("veth") || s.startsWith("br-") || s.startsWith("virbr")
				|| s.startsWith("vmnet") || s.startsWith("vboxnet") || s.startsWith("tun") || s.startsWith("tap");
	}

	// Direccion local que el sistema usaria para salir a Internet. No se envia
	// ningun paquete: connect() sobre UDP solo consulta la tabla de rutas.
	private static Inet4Address findOutboundAddress() {
		try (DatagramSocket socket = new DatagramSocket()) {
			socket.connect(InetAddress.getByName("8.8.8.8"), 9);
			InetAddress addr = socket.getLocalAddress();
			if (addr instanceof Inet4Address && !addr.isAnyLocalAddress() && !addr.isLoopbackAddress()) {
				return (Inet4Address) addr;
			}
		} catch (Exception e) {
			// Sin ruta por defecto: se ignora y se usa otro criterio
		}
		return null;
	}
}