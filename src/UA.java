import java.net.InetAddress;
import java.net.UnknownHostException;

import ua.UaUserLayer;

public class UA {
	private static final String USAGE = "Uso: java UA <usuarioSIP> <puertoEscuchaUA> <IPProxy> <puertoEscuchaProxy> <debug(true/false)> <tiempo_registro>";

	public static void main(String[] args) throws Exception {
		System.out.println("UA launching with args: " + String.join(", ", args));
		// Validacion del numero y formato de los 6 argumentos de arranque
		if (args.length != 6) {
			exitWithError("Numero de argumentos incorrecto (esperados 6, recibidos " + args.length + ").");
		}

		String rawUser = args[0].trim();
		if (rawUser.isEmpty() || rawUser.matches(".*\\s+.*")) {
			exitWithError("usuarioSIP invalido: '" + args[0] + "'.");
		}
		String userName = rawUser;
		String domain = "SMA";
		if (rawUser.contains("@")) {
			int atIdx = rawUser.indexOf('@');
			if (atIdx == 0 || atIdx == rawUser.length() - 1 || rawUser.indexOf('@', atIdx + 1) != -1) {
				exitWithError("Formato de usuarioSIP invalido (esperado usuario o usuario@dominio): '" + args[0] + "'.");
			}
			domain = rawUser.substring(atIdx + 1);
			userName = rawUser.substring(0, atIdx);
		}

		if (!userName.matches("\\w+") || !domain.matches("[\\w\\.]+")) {
			exitWithError("usuarioSIP solo admite letras, numeros y _ (y puntos en el dominio): '" + args[0] + "'.");
		}

		int listenPort = parsePort(args[1], "puertoEscuchaUA");
		String proxyAddress = args[2].trim();
		if (proxyAddress.isEmpty() || proxyAddress.matches(".*\\s+.*")) {
			exitWithError("IPProxy invalida: '" + args[2] + "'.");
		}
		try {
			InetAddress.getByName(proxyAddress);
		} catch (UnknownHostException e) {
			exitWithError("No se puede resolver IPProxy '" + proxyAddress + "': " + e.getMessage());
		}
		int proxyPort = parsePort(args[3], "puertoEscuchaProxy");
		boolean debug = parseStrictBoolean(args[4], "debug");
		int registerTime = parsePositiveInt(args[5], "tiempo_registro");

		UaUserLayer userLayer = new UaUserLayer(userName, domain, listenPort, proxyAddress, proxyPort, debug,
				registerTime);

		new Thread() {
			@Override
			public void run() {
				userLayer.startListeningNetwork();
			}
		}.start();

		// Registro en el proxy: bloquea hasta recibir el 200 OK (si es 404 el UA finaliza)
		userLayer.register();

		userLayer.startListeningKeyboard();
	}

	/** Valida que el argumento sea un puerto TCP/UDP valido (1-65535). */
	private static int parsePort(String value, String name) {
		int port = parsePositiveInt(value, name);
		if (port > 65535) {
			exitWithError(name + " fuera de rango (1-65535): '" + value + "'.");
		}
		return port;
	}

	/** Valida que el argumento sea un numero entero estrictamente positivo. */
	private static int parsePositiveInt(String value, String name) {
		try {
			int parsed = Integer.parseInt(value.trim());
			if (parsed <= 0) {
				exitWithError(name + " debe ser un entero positivo: '" + value + "'.");
			}
			return parsed;
		} catch (NumberFormatException e) {
			exitWithError(name + " debe ser un numero entero valido: '" + value + "'.");
			return -1;
		}
	}

	/** Valida estrictamente 'true' o 'false' (evita que Boolean.parseBoolean acepte otros valores). */
	private static boolean parseStrictBoolean(String value, String name) {
		String normalized = value.trim();
		if ("true".equalsIgnoreCase(normalized)) {
			return true;
		}
		if ("false".equalsIgnoreCase(normalized)) {
			return false;
		}
		exitWithError(name + " debe ser 'true' o 'false': '" + value + "'.");
		return false;
	}

	private static void exitWithError(String message) {
		System.err.println("Error en argumentos de arranque: " + message);
		System.err.println(USAGE);
		System.exit(1);
	}
}