package sipServlet;

/** API: interfaz que implementa todo SIP Servlet (solo se atiende el INVITE). */
public interface SIPServletInterface {
	public void doInvite(SipServletRequestInterface request);
}
