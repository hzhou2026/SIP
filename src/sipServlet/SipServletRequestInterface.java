package sipServlet;

/** API: datos del INVITE y acciones disponibles para el Servlet. */
public interface SipServletRequestInterface {
	public String getCallerURI();

	public String getCalleeURI();

	public SipServletResponseInterface createResponse(int statuscode);

	public ProxyInterface getProxy();
}
