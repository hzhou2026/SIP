package proxy;

import java.io.IOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import mensajesSIP.BusyHereMessage;
import mensajesSIP.InviteMessage;
import mensajesSIP.NotFoundMessage;
import mensajesSIP.OKMessage;
import mensajesSIP.RegisterMessage;
import mensajesSIP.RequestTimeoutMessage;
import mensajesSIP.SIPMessage;
import mensajesSIP.ServiceUnavailableMessage;
import sipServlet.SIPServletInterface;
import sipServlet.SipServletRequest;
import sipServlet.UsersServletReader;

public class ProxyUserLayer {
	// Usuarios permitidos (en minusculas: la comparacion no distingue mayusculas)
	private static final List<String> VALID_USERS = Arrays.asList("alice@sma", "bob@sma", "carol@sma",
			"dave@sma", "boss@sma");

	// Localizacion de un usuario registrado: contacto (ip:puerto) y marca temporal de fin de registro
	private static class Registration {
		final String contact;
		final long expiresAt;

		Registration(String contact, long expiresAt) {
			this.contact = contact;
			this.expiresAt = expiresAt;
		}
	}

	// Tabla de registro/localizacion. Un nuevo registro de un usuario sustituye al anterior.
	private Map<String, Registration> registrations = new HashMap<String, Registration>();

	private ProxyTransactionLayer transactionLayer;

	// URI del usuario (en minusculas) -> clase de su SIP Servlet (users.xml)
	private final Map<String, String> servlets;

	public ProxyUserLayer(int listenPort, boolean looseRouting, boolean debug)
			throws SocketException, UnknownHostException {
		try {
			this.servlets = UsersServletReader.load();
		} catch (Exception e) {
			System.err.println("Error al cargar los SIP Servlets: " + e.getMessage());
			System.exit(1);
			throw new IllegalStateException(e);
		}
		System.out.println("SIP Servlets desplegados: " + servlets);
		this.transactionLayer = new ProxyTransactionLayer(listenPort, looseRouting, debug, this);
	}

	public void onRegisterReceived(RegisterMessage registerMessage) throws IOException {
		String user = registerMessage.getToUri().substring("sip:".length()).toLowerCase();
		String[] origin = registerMessage.getVias().get(0).split(":");
		String originAddress = origin[0];
		int originPort = Integer.parseInt(origin[1]);

		if (!VALID_USERS.contains(user)) {
			NotFoundMessage notFound = new NotFoundMessage();
			notFound.setVias(registerMessage.getVias());
			notFound.setToName(registerMessage.getToName());
			notFound.setToUri(registerMessage.getToUri());
			notFound.setFromName(registerMessage.getFromName());
			notFound.setFromUri(registerMessage.getFromUri());
			notFound.setCallId(registerMessage.getCallId());
			notFound.setcSeqNumber(registerMessage.getcSeqNumber());
			notFound.setcSeqStr(registerMessage.getcSeqStr());
			notFound.setContact(registerMessage.getContact());
			notFound.setContentLength(0);
			transactionLayer.send(notFound, originAddress, originPort);
			return;
		}

		long expires = Long.parseLong(registerMessage.getExpires());
		Registration current = registrations.get(user);
		// Un terminal antiguo no puede anular (Expires: 0) el registro de otro mas reciente
		if (expires > 0 || current == null || current.contact.equals(registerMessage.getContact())) {
			registrations.put(user, new Registration(registerMessage.getContact(),
					System.currentTimeMillis() + expires * 1000));
		}

		OKMessage ok = new OKMessage();
		ok.setVias(registerMessage.getVias());
		ok.setToName(registerMessage.getToName());
		ok.setToUri(registerMessage.getToUri());
		ok.setFromName(registerMessage.getFromName());
		ok.setFromUri(registerMessage.getFromUri());
		ok.setCallId(registerMessage.getCallId());
		ok.setcSeqNumber(registerMessage.getcSeqNumber());
		ok.setcSeqStr(registerMessage.getcSeqStr());
		ok.setContact(registerMessage.getContact());
		ok.setContentLength(0);
		transactionLayer.send(ok, originAddress, originPort);
	}

	// Registro vigente (existente y no caducado) del usuario de una URI sip:usuario@dominio
	private Registration findRegistration(String uri) {
		Registration registration = registrations.get(uri.substring("sip:".length()).toLowerCase());
		if (registration != null && registration.expiresAt > System.currentTimeMillis()) {
			return registration;
		}
		return null;
	}

	// INVITE de A: se ejecuta el Servlet (si lo hay) y se progresa o rechaza la llamada.
	public void onInviteReceived(InviteMessage inviteMessage) throws IOException {
		System.out.println("Received INVITE from " + inviteMessage.getFromName());
		String callerUri = inviteMessage.getFromUri();
		String calleeUri = inviteMessage.getToUri();

		if (findRegistration(callerUri) == null) {
			System.out.println("Llamante no registrado: se responde 404 Not Found");
			reject(inviteMessage, 404);
			return;
		}

		// Primero el Servlet del llamado; en su defecto, el del llamante
		String className = servlets.get(calleeUri.toLowerCase());
		if (className == null) {
			className = servlets.get(callerUri.toLowerCase());
		}

		String targetUri = calleeUri;
		if (className != null) {
			SipServletRequest request = new SipServletRequest(callerUri, calleeUri);
			if (!invokeServlet(className, request)) {
				reject(inviteMessage, 503);
				return;
			}
			if (request.getStatusCode() != 0) {
				reject(inviteMessage, request.getStatusCode());
				return;
			}
			targetUri = request.getTarget();
			if (targetUri == null) {
				System.out.println("El Servlet no ha tomado ninguna decision: 503");
				reject(inviteMessage, 503);
				return;
			}
		}

		Registration target = findRegistration(targetUri);
		if (target == null) {
			System.out.println("Destino " + targetUri + " no registrado: se responde 404 Not Found");
			reject(inviteMessage, 404);
			return;
		}

		inviteMessage.setDestination(targetUri);
		String[] contact = target.contact.split(":");
		transactionLayer.forwardInviteToB(inviteMessage, contact[0], Integer.parseInt(contact[1]));
	}

	// Carga dinamica del Servlet e invocacion de doInvite
	private boolean invokeServlet(String className, SipServletRequest request) {
		System.out.println("Invocando doInvite de " + className);
		try {
			SIPServletInterface servlet = (SIPServletInterface) Class.forName(className)
					.getDeclaredConstructor().newInstance();
			servlet.doInvite(request);
		} catch (Exception | LinkageError e) {
			System.err.println("Error al ejecutar el Servlet " + className + ": " + e);
			return false;
		}
		System.out.println("Resultado de doInvite: " + (request.getStatusCode() != 0
				? "rechazar con " + request.getStatusCode()
				: "proxyTo " + request.getTarget()));
		return true;
	}

	// Respuesta de error al llamante. El enunciado solo define 404, 408, 486 y 503:
	// cualquier otro codigo pedido por un Servlet se envia como 486.
	private void reject(InviteMessage invite, int code) throws IOException {
		SIPMessage response;
		if (code == 404) {
			NotFoundMessage m = new NotFoundMessage();
			m.setVias(invite.getVias());
			m.setToName(invite.getToName());
			m.setToUri(invite.getToUri());
			m.setFromName(invite.getFromName());
			m.setFromUri(invite.getFromUri());
			m.setCallId(invite.getCallId());
			m.setcSeqNumber(invite.getcSeqNumber());
			m.setcSeqStr(invite.getcSeqStr());
			m.setContact(invite.getContact());
			m.setContentLength(0);
			response = m;
		} else if (code == 408) {
			RequestTimeoutMessage m = new RequestTimeoutMessage();
			m.setVias(invite.getVias());
			m.setToName(invite.getToName());
			m.setToUri(invite.getToUri());
			m.setFromName(invite.getFromName());
			m.setFromUri(invite.getFromUri());
			m.setCallId(invite.getCallId());
			m.setcSeqNumber(invite.getcSeqNumber());
			m.setcSeqStr(invite.getcSeqStr());
			m.setContentLength(0);
			response = m;
		} else if (code == 503) {
			ServiceUnavailableMessage m = new ServiceUnavailableMessage();
			m.setVias(invite.getVias());
			m.setToName(invite.getToName());
			m.setToUri(invite.getToUri());
			m.setFromName(invite.getFromName());
			m.setFromUri(invite.getFromUri());
			m.setCallId(invite.getCallId());
			m.setcSeqNumber(invite.getcSeqNumber());
			m.setcSeqStr(invite.getcSeqStr());
			m.setContentLength(0);
			response = m;
		} else {
			if (code != 486) {
				System.out.println("Codigo " + code + " no soportado: se envia 486 Busy Here");
			}
			BusyHereMessage m = new BusyHereMessage();
			m.setVias(invite.getVias());
			m.setToName(invite.getToName());
			m.setToUri(invite.getToUri());
			m.setFromName(invite.getFromName());
			m.setFromUri(invite.getFromUri());
			m.setCallId(invite.getCallId());
			m.setcSeqNumber(invite.getcSeqNumber());
			m.setcSeqStr(invite.getcSeqStr());
			m.setContentLength(0);
			response = m;
		}
		transactionLayer.sendFailureToA(response);
	}

	public void startListening() {
		transactionLayer.startListening();
	}
}
