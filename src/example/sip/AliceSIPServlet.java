package example.sip;

import java.time.LocalTime;

import sipServlet.SIPServletInterface;
import sipServlet.SipServletRequestInterface;

/**
 * Servicio de Alice:
 * - Entrantes: solo de boss y de 09:00 a 17:00.
 * - Salientes (a usuarios sin Servlet): solo de 10:00 a 11:00.
 */
public class AliceSIPServlet implements SIPServletInterface {
	private static final String OWNER = "sip:alice@SMA";
	private static final String BOSS = "sip:boss@SMA";
	private static final int REJECT = 486;

	@Override
	public void doInvite(SipServletRequestInterface request) {
		String caller = request.getCallerURI();
		String callee = request.getCalleeURI();
		LocalTime now = now();
		boolean allowed;

		if (OWNER.equalsIgnoreCase(callee)) {
			allowed = BOSS.equalsIgnoreCase(caller) && isBetween(now, 9, 17);
		} else {
			allowed = isBetween(now, 10, 11);
		}

		System.out.println("[AliceSIPServlet] " + caller + " -> " + callee + " a las " + now.withNano(0)
				+ ": " + (allowed ? "permitida" : "rechazada"));
		if (allowed) {
			request.getProxy().proxyTo(callee);
		} else {
			request.createResponse(REJECT).send();
		}
	}

	// Inicio incluido, fin excluido
	private static boolean isBetween(LocalTime time, int startHour, int endHour) {
		return !time.isBefore(LocalTime.of(startHour, 0)) && time.isBefore(LocalTime.of(endHour, 0));
	}

	// Para pruebas: -Dsip.hora=10:30 simula la hora; sin ella se usa la del sistema
	private static LocalTime now() {
		String fake = System.getProperty("sip.hora");
		return fake != null ? LocalTime.parse(fake) : LocalTime.now();
	}
}
