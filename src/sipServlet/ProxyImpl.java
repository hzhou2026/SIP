package sipServlet;

/** proxyTo() anota el destino en la peticion; el INVITE lo reenvia el proxy. */
public class ProxyImpl implements ProxyInterface {
	private final SipServletRequest request;

	ProxyImpl(SipServletRequest request) {
		this.request = request;
	}

	@Override
	public void proxyTo(String uri) {
		request.forwardTo(uri);
	}
}
