package ua;

import java.io.IOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.Scanner;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import common.FindMyIPv4;
import mensajesSIP.ByeMessage;
import mensajesSIP.InviteMessage;
import mensajesSIP.OKMessage;
import mensajesSIP.RegisterMessage;
import mensajesSIP.SDPMessage;

public class UaUserLayer {
	// Estado de la llamada
	private static final int IDLE = 0; // fuera de llamada
	private static final int CALLING = 1; // llamante: INVITE enviado, esperando respuesta
	private static final int RINGING = 2; // llamado: sonando, esperando que el usuario conteste
	private static final int ANSWERED = 3; // llamado: 200 OK enviado, esperando el ACK
	private static final int IN_CALL = 4; // llamada activa (ACK o 200 OK recibido)
	private static final int BYE_SENT = 5; // BYE enviado, esperando su 200 OK
	private static final int RING_TIMEOUT_MS = 10000;
	private volatile int state = IDLE;

	public static final ArrayList<Integer> RTPFLOWS = new ArrayList<Integer>(
			Arrays.asList(new Integer[] { 99, 90 }));

	private UaTransactionLayer transactionLayer;

	private String myAddress; // IP anunciada en Via, Contact y SDP
	private int rtpPort;
	private int listenPort;

	// Datos de registro
	private String userName;
	private String domain;
	private int registerTime; // segundos (cabecera Expires)
	private String registerCallId = UUID.randomUUID().toString();
	private int registerCSeq = 0;
	private Timer registerTimer;
	private CountDownLatch registered = new CountDownLatch(1);
	private volatile boolean registeredOk = false;
	private long registrationExpiresAt = 0;
	private long lastRegisterSentAt = 0;

	// Datos de la llamada actual
	private boolean isCaller; // true: llamante; false: llamado
	private String callId;
	private int nextCSeq = 1; // CSeq del proximo INVITE (avanza de 2 en 2: INVITE y BYE)
	private int callCSeq; // CSeq del INVITE; el BYE usa callCSeq + 1
	private String peerName;
	private String peerUri;
	private String peerContact; // ip:puerto del otro extremo (sin loose-routing)
	private String peerRoute; // ip:puerto del proxy (con loose-routing)
	private Timer ringTimer;
	private String pendingDestination = null; // INVITE a la espera del nuevo registro
	private boolean exitRequested = false; // se ha tecleado salir/exit

	public UaUserLayer(String userName, String domain, int listenPort, String proxyAddress, int proxyPort,
			boolean debug, int registerTime) throws SocketException, UnknownHostException {
		this.myAddress = FindMyIPv4.findMyIPv4Address(proxyAddress).getHostAddress();
		System.out.println("IP anunciada en los mensajes SIP: " + myAddress);
		this.userName = userName;
		this.domain = domain;
		this.registerTime = registerTime;
		this.transactionLayer = new UaTransactionLayer(listenPort, proxyAddress, proxyPort, debug, this);
		this.listenPort = listenPort;
		this.rtpPort = listenPort + 1;
	}

	public String getContact() {
		return myAddress + ":" + listenPort;
	}

	public boolean isIdle() {
		return state == IDLE;
	}

	// ------------------------------------------------------------------
	// REGISTER
	// ------------------------------------------------------------------

	// Registra al usuario en el proxy y espera a recibir el 200 OK
	public void register() throws IOException, InterruptedException {
		sendRegister();
		registered.await();
	}

	/** Comprueba que el registro este confirmado y no haya caducado. */
	private boolean isRegistrationValid() {
		return registeredOk && System.currentTimeMillis() < registrationExpiresAt;
	}

	/** Envia un nuevo REGISTER (o renovacion) invalidando el estado vigente hasta recibir 200 OK. */
	private void sendRegister() throws IOException {
		synchronized (transactionLayer) {
			if (transactionLayer.isRegistering()) {
				return;
			}
			registeredOk = false;
			lastRegisterSentAt = System.currentTimeMillis();
			transactionLayer.register(buildRegister(registerTime));
		}
	}

	private RegisterMessage buildRegister(int expires) {
		RegisterMessage registerMessage = new RegisterMessage();
		registerMessage.setDestination("sip:" + domain);
		registerMessage.setVias(new ArrayList<String>(Arrays.asList(this.myAddress + ":" + this.listenPort)));
		registerMessage.setMaxForwards(70);
		registerMessage.setToName(userName);
		registerMessage.setToUri("sip:" + userName + "@" + domain);
		registerMessage.setFromName(userName);
		registerMessage.setFromUri("sip:" + userName + "@" + domain);
		registerMessage.setCallId(registerCallId);
		registerCSeq++;
		registerMessage.setcSeqNumber(String.valueOf(registerCSeq));
		registerMessage.setcSeqStr("REGISTER");
		registerMessage.setContact(myAddress + ":" + listenPort);
		registerMessage.setExpires(String.valueOf(expires));
		registerMessage.setContentLength(0);
		return registerMessage;
	}

	// 200 OK al REGISTER: se permiten llamadas y se programa el siguiente registro al expirar este
	public void onRegisterResponseReceived() {
		registeredOk = true;
		registrationExpiresAt = lastRegisterSentAt + registerTime * 1000L;
		registered.countDown();
		if (registerTimer != null) {
			registerTimer.cancel();
		}
		registerTimer = new Timer(true);
		registerTimer.schedule(new TimerTask() {
			@Override
			public void run() {
				try {
					sendRegister();
				} catch (IOException e) {
					System.err.println(e.getMessage());
				}
			}
		}, registerTime * 1000L);
		sendPendingInvite();
	}

	private void sendPendingInvite() {
		String destination = pendingDestination;
		pendingDestination = null;
		if (destination == null) {
			return;
		}
		if (state != IDLE) {
			System.out.println("INVITE a " + destination + " descartado: ya hay otra llamada");
			return;
		}
		try {
			invite(destination);
		} catch (IOException e) {
			System.err.println(e.getMessage());
		}
	}

	// 404 al REGISTER: usuario no permitido, el UA finaliza
	public void onRegisterNotFound() {
		System.out.println("Usuario no registrado en el proxy (404 Not Found). Finalizando.");
		System.exit(1);
	}

	// ------------------------------------------------------------------
	// Llamada entrante (llamado)
	// ------------------------------------------------------------------

	public void onInviteReceived(InviteMessage inviteMessage) throws IOException {
		System.out.println("Received INVITE from " + inviteMessage.getFromName());
		isCaller = false;
		callId = inviteMessage.getCallId();
		callCSeq = Integer.parseInt(inviteMessage.getcSeqNumber());
		peerName = inviteMessage.getFromName();
		peerUri = inviteMessage.getFromUri();
		peerContact = inviteMessage.getContact();
		peerRoute = inviteMessage.getRecordRoute();
		state = RINGING;
		transactionLayer.sendRinging(); // 180 Ringing
		startRingTimer();
		System.out.println("Llamada entrante de " + peerName + ": teclea S para contestar o N para rechazar");
	}

	private void startRingTimer() {
		cancelRingTimer();
		final Timer timer = new Timer(true);
		ringTimer = timer;
		timer.schedule(new TimerTask() {
			@Override
			public void run() {
				onRingTimeout(timer);
			}
		}, RING_TIMEOUT_MS);
	}

	private void cancelRingTimer() {
		if (ringTimer != null) {
			ringTimer.cancel();
			ringTimer = null;
		}
	}

	// Pasados 10 s sin contestar: 408 Request Timeout
	private void onRingTimeout(Timer timer) {
		synchronized (transactionLayer) {
			if (timer != ringTimer || state != RINGING) {
				return;
			}
			ringTimer = null;
			state = IDLE;
			System.out.println("Llamada no contestada en 10 s: se responde 408 Request Timeout");
			try {
				transactionLayer.sendRequestTimeout();
			} catch (IOException e) {
				System.err.println(e.getMessage());
			}
		}
	}

	private void answerCall(boolean accept) throws IOException {
		cancelRingTimer();
		if (accept) {
			SDPMessage sdpMessage = new SDPMessage();
			sdpMessage.setIp(this.myAddress);
			sdpMessage.setPort(this.rtpPort);
			sdpMessage.setOptions(RTPFLOWS);
			state = ANSWERED;
			transactionLayer.sendOK(sdpMessage);
		} else {
			state = IDLE;
			System.out.println("Llamada rechazada: se responde 486 Busy Here");
			transactionLayer.sendBusyHere();
		}
	}

	// ACK al 200 OK: la llamada queda activa en el llamado
	public void onAckReceived() {
		if (state == ANSWERED) {
			state = IN_CALL;
			System.out.println("ACK recibido: llamada establecida con " + peerName + ". Teclea BYE para finalizarla.");
		}
	}

	// ------------------------------------------------------------------
	// Llamada saliente (llamante)
	// ------------------------------------------------------------------

	// 100 Trying / 180 Ringing
	public void onProvisionalReceived(String description) {
		System.out.println("Recibido " + description);
	}

	// 200 OK al INVITE (el ACK ya lo ha enviado la capa de transaccion)
	public void onOKReceived(OKMessage okMessage) {
		peerContact = okMessage.getContact();
		peerRoute = okMessage.getRecordRoute();
		state = IN_CALL;
		System.out.println("Llamada establecida con " + peerName + ". Teclea BYE para finalizarla.");
	}

	// 404 / 408 / 486 / 503 al INVITE
	public void onCallFailed(String description) {
		state = IDLE;
		System.out.println("Llamada no establecida: " + description);
	}

	// ------------------------------------------------------------------
	// BYE
	// ------------------------------------------------------------------

	private void commandBye() throws IOException {
		if (state != IN_CALL) {
			System.out.println("Error: no hay ninguna llamada activa, BYE no enviado");
			return;
		}
		ByeMessage byeMessage = new ByeMessage();
		byeMessage.setDestination(peerUri);
		byeMessage.setVias(new ArrayList<String>(Arrays.asList(getContact())));
		byeMessage.setMaxForwards(70);
		byeMessage.setToName(peerName);
		byeMessage.setToUri(peerUri);
		byeMessage.setFromName(userName);
		byeMessage.setFromUri("sip:" + userName + "@" + domain);
		byeMessage.setCallId(callId);
		byeMessage.setcSeqNumber(String.valueOf(callCSeq + 1));
		byeMessage.setcSeqStr("BYE");
		byeMessage.setContentLength(0);
		state = BYE_SENT;
		if (peerRoute != null) {
			// Con loose-routing el BYE lleva Route y pasa por el proxy
			byeMessage.setRoute(peerRoute);
			String[] target = peerRoute.trim().split(";")[0].split(":"); // sin el parametro ;lr
			transactionLayer.send(byeMessage, target[0], Integer.parseInt(target[1]));
		} else {
			// Sin loose-routing el BYE va extremo a extremo, al Contact del otro UA
			String[] contact = peerContact.split(":");
			transactionLayer.send(byeMessage, contact[0], Integer.parseInt(contact[1]));
		}
	}

	// BYE recibido del otro extremo: valida estado, metodo y Call-ID antes de responder 200 OK
	public void onByeReceived(ByeMessage byeMessage) throws IOException {
		if ((state != IN_CALL && state != ANSWERED && state != BYE_SENT)
				|| !"BYE".equals(byeMessage.getcSeqStr())
				|| !Objects.equals(String.valueOf(callCSeq + 1), byeMessage.getcSeqNumber())
				|| !Objects.equals(byeMessage.getCallId(), callId)) {
			System.err.println("Unexpected message, throwing away");
			return;
		}
		OKMessage ok = new OKMessage();
		ok.setVias(new ArrayList<String>(byeMessage.getVias()));
		ok.setToName(byeMessage.getToName());
		ok.setToUri(byeMessage.getToUri());
		ok.setFromName(byeMessage.getFromName());
		ok.setFromUri(byeMessage.getFromUri());
		ok.setCallId(byeMessage.getCallId());
		ok.setcSeqNumber(byeMessage.getcSeqNumber());
		ok.setcSeqStr(byeMessage.getcSeqStr());
		ok.setContact(getContact());
		ok.setContentLength(0);
		String[] origin = byeMessage.getVias().get(0).split(":");
		transactionLayer.send(ok, origin[0], Integer.parseInt(origin[1]));
		endCall("Llamada finalizada por " + peerName + " (BYE recibido)");
	}

	// 200 OK a nuestro BYE: valida estado, metodo, numero de CSeq (callCSeq + 1) y Call-ID
	public void onByeOKReceived(OKMessage okMessage) {
		if (state != BYE_SENT
				|| !"BYE".equals(okMessage.getcSeqStr())
				|| !Objects.equals(String.valueOf(callCSeq + 1), okMessage.getcSeqNumber())
				|| !Objects.equals(okMessage.getCallId(), callId)) {
			System.err.println("Unexpected message, throwing away");
			return;
		}
		endCall("Llamada finalizada (200 OK al BYE recibido)");
	}

	private void endCall(String message) {
		peerContact = null;
		peerRoute = null;
		state = IDLE;
		System.out.println(message);
		if (exitRequested) {
			exit();
		}
	}

	// ------------------------------------------------------------------
	// Salir
	// ------------------------------------------------------------------

	// Con llamada activa envia el BYE y sale al recibir el 200 OK. Si hay una
	// senalizacion a medias avisa, y una segunda orden fuerza la salida.
	private void commandExit() throws IOException {
		boolean repeated = exitRequested;
		exitRequested = true;
		if (state == IDLE || repeated) {
			exit();
		} else if (state == RINGING) {
			answerCall(false); // rechaza la llamada entrante (486)
			exit();
		} else if (state == IN_CALL) {
			commandBye();
		} else {
			System.out.println("Hay una operacion en curso. Teclea salir otra vez para forzar la salida.");
		}
	}

	// Anula el registro (REGISTER con Expires: 0) y termina la aplicacion
	private void exit() {
		if (registerTimer != null) {
			registerTimer.cancel();
		}
		try {
			transactionLayer.register(buildRegister(0));
		} catch (IOException e) {
			System.err.println("No se ha podido anular el registro: " + e.getMessage());
		}
		System.out.println("Saliendo...");
		System.exit(0);
	}

	// ------------------------------------------------------------------
	// Teclado
	// ------------------------------------------------------------------

	public void startListeningNetwork() {
		transactionLayer.startListeningNetwork();
	}

	public void startListeningKeyboard() {
		try (Scanner scanner = new Scanner(System.in)) {
			while (true) {
				prompt();
				String line = scanner.nextLine();
				if (!line.isEmpty()) {
					command(line);
				}
			}
		} catch (Exception e) {
			System.err.println(e.getMessage());
			e.printStackTrace();
		}
	}

	private void prompt() {
		System.out.println("");
		switch (state) {
		case IDLE:
			promptIdle();
			break;
		case CALLING:
			System.out.println("Llamando a " + peerName + "... (esperando respuesta)");
			break;
		case RINGING:
			System.out.println("Llamada entrante de " + peerName + ": S / N");
			break;
		case ANSWERED:
			System.out.println("Llamada contestada (esperando ACK)");
			break;
		case IN_CALL:
			System.out.println("En llamada como " + (isCaller ? "llamante" : "llamado") + ": BYE");
			break;
		case BYE_SENT:
			System.out.println("BYE enviado (esperando 200 OK)");
			break;
		default:
			throw new IllegalStateException("Unexpected state: " + state);
		}
		System.out.print("> ");
	}

	private void promptIdle() {
		System.out.println("INVITE xxx | salir");
	}

	private void command(String line) throws IOException {
		String[] parts = line.trim().split("\\s+");
		// Mismo cerrojo que la capa de transaccion: el teclado y la red no se solapan
		synchronized (transactionLayer) {
			if (state == RINGING && parts.length == 1
					&& (parts[0].equalsIgnoreCase("S") || parts[0].equalsIgnoreCase("N"))) {
				answerCall(parts[0].equalsIgnoreCase("S"));
			} else if (parts[0].equalsIgnoreCase("INVITE")) {
				commandInvite(parts);
			} else if (parts[0].equalsIgnoreCase("BYE")) {
				commandBye();
			} else if (parts[0].equalsIgnoreCase("salir") || parts[0].equalsIgnoreCase("exit")) {
				commandExit();
			} else {
				System.out.println("Bad command");
			}
		}
	}

	private void commandInvite(String[] parts) throws IOException {
		if (state != IDLE) {
			System.out.println("Error: solo se soporta una llamada simultaneamente");
			return;
		}
		if (parts.length != 2) {
			System.out.println("Uso: INVITE usuarioDestino");
			return;
		}
		if (!parts[1].matches("\\w+")) {
			System.out.println("Error: usuario destino no valido (solo letras, numeros y _)");
			return;
		}
		if (!isRegistrationValid()) {
			// El INVITE se envia cuando llegue el 200 OK del nuevo REGISTER
			System.out.println("Registro caducado: se registra de nuevo y despues se envia el INVITE.");
			pendingDestination = parts[1];
			sendRegister();
			return;
		}
		invite(parts[1]);
	}

	private void invite(String destination) throws IOException {
		System.out.println("Inviting...");

		isCaller = true;
		callId = UUID.randomUUID().toString();
		callCSeq = nextCSeq;
		nextCSeq += 2;
		peerName = destination;
		peerUri = "sip:" + destination + "@" + domain;

		SDPMessage sdpMessage = new SDPMessage();
		sdpMessage.setIp(this.myAddress);
		sdpMessage.setPort(this.rtpPort);
		sdpMessage.setOptions(RTPFLOWS);

		InviteMessage inviteMessage = new InviteMessage();
		inviteMessage.setDestination(peerUri);
		inviteMessage.setVias(new ArrayList<String>(Arrays.asList(this.myAddress + ":" + this.listenPort)));
		inviteMessage.setMaxForwards(70);
		inviteMessage.setToName(peerName);
		inviteMessage.setToUri(peerUri);
		inviteMessage.setFromName(userName);
		inviteMessage.setFromUri("sip:" + userName + "@" + domain);
		inviteMessage.setCallId(callId);
		inviteMessage.setcSeqNumber(String.valueOf(callCSeq));
		inviteMessage.setcSeqStr("INVITE");
		inviteMessage.setContact(myAddress + ":" + listenPort);
		inviteMessage.setContentType("application/sdp");
		inviteMessage.setContentLength(sdpMessage.toStringMessage().getBytes().length);
		inviteMessage.setSdp(sdpMessage);

		state = CALLING;
		transactionLayer.call(inviteMessage);
	}

}
