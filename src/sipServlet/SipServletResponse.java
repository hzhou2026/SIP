package sipServlet;

/** send() anota el codigo en la peticion; el mensaje SIP lo envia el proxy. */
public class SipServletResponse implements SipServletResponseInterface {
	private final SipServletRequest request;
	private final int statusCode;

	SipServletResponse(SipServletRequest request, int statusCode) {
		this.request = request;
		this.statusCode = statusCode;
	}

	@Override
	public void send() {
		request.reject(statusCode);
	}
}
