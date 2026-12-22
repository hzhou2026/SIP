import proxy.ProxyUserLayer;

public class Proxy {
	private static final String USAGE = "Uso: java Proxy [<puertoEscuchaProxy> <loose-routing(true/false)> <debug(true/false)>]";

	public static void main(String[] args) throws Exception {
		System.out.println("Proxy launching with args: " + String.join(", ", args));
		// Se permite arrancar sin argumentos (valores por defecto) o con los 3 parametros completos
		if (args.length != 0 && args.length != 3) {
			exitWithError("Numero de argumentos incorrecto (esperados 0 o 3, recibidos " + args.length + ").");
		}
		int listenPort = 5060;
		boolean looseRouting = true;
		boolean debug = true;
		if (args.length == 3) {
			listenPort = parsePort(args[0], "puertoEscuchaProxy");
			looseRouting = parseStrictBoolean(args[1], "loose-routing");
			debug = parseStrictBoolean(args[2], "debug");
		}
		System.out.println("Debug Mode: " + debug);
		System.out.println("Loose Routing: " + looseRouting);
		ProxyUserLayer userLayer = new ProxyUserLayer(listenPort, looseRouting, debug);
		userLayer.startListening();
	}

	/** Valida que el argumento sea un puerto valido (1-65535). */
	private static int parsePort(String value, String name) {
		try {
			int port = Integer.parseInt(value.trim());
			if (port < 1 || port > 65535) {
				exitWithError(name + " fuera de rango (1-65535): '" + value + "'.");
			}
			return port;
		} catch (NumberFormatException e) {
			exitWithError(name + " debe ser un numero entero valido: '" + value + "'.");
			return -1;
		}
	}

	/** Valida estrictamente 'true' o 'false'. */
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