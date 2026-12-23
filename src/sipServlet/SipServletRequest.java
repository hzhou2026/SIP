package sipServlet;

/**
 * Peticion que el contenedor entrega a doInvite(). Guarda la decision del Servlet
 * para que el proxy la lea al terminar la invocacion. Los metodos que no estan en
 * la interfaz son de uso exclusivo del contenedor.
 */
public class SipServletRequest implements SipServletRequestInterface {
	private final String callerURI;
	private final String calleeURI;
	private int statusCode = 0; // 0: sin respuesta de error
	private String target = null; // null: sin proxyTo

	public SipServletRequest(String callerURI, String calleeURI) {
		this.callerURI = callerURI;
		this.calleeURI = calleeURI;
	}

	@Override
	public String getCallerURI() {
		return callerURI;
	}

	@Override
	public String getCalleeURI() {
		return calleeURI;
	}

	@Override
	public SipServletResponseInterface createResponse(int statuscode) {
		return new SipServletResponse(this, statuscode);
	}

	@Override
	public ProxyInterface getProxy() {
		return new ProxyImpl(this);
	}

	// Solo cuenta la primera decision que tome el Servlet
	void reject(int code) {
		if (isDecided()) {
			System.out.println("[Servlet] Ya habia una decision tomada: se ignora send()");
		} else if (code < 300 || code > 699) {
			System.out.println("[Servlet] Codigo no valido para rechazar: " + code);
		} else {
			statusCode = code;
		}
	}

	void forwardTo(String uri) {
		if (isDecided()) {
			System.out.println("[Servlet] Ya habia una decision tomada: se ignora proxyTo()");
		} else {
			target = uri;
		}
	}

	private boolean isDecided() {
		return statusCode != 0 || target != null;
	}

	public int getStatusCode() {
		return statusCode;
	}

	public String getTarget() {
		return target;
	}
}
