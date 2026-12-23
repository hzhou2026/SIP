package example.sip;

import sipServlet.SIPServletInterface;
import sipServlet.SipServletRequestInterface;

/** Desvio: las llamadas dirigidas a dave se entregan a carol. */
public class RedirectSIPServlet implements SIPServletInterface {
	private static final String OWNER = "sip:dave@SMA";
	private static final String TARGET = "sip:carol@SMA";

	@Override
	public void doInvite(SipServletRequestInterface request) {
		String callee = request.getCalleeURI();
		// Si el propietario es el llamante, la llamada progresa sin cambios
		String destination = OWNER.equalsIgnoreCase(callee) ? TARGET : callee;
		System.out.println("[RedirectSIPServlet] " + request.getCallerURI() + " -> " + callee
				+ ": se progresa hacia " + destination);
		request.getProxy().proxyTo(destination);
	}
}
