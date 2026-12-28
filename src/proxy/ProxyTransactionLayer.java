package proxy;

import java.io.IOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Timer;
import java.util.TimerTask;

import common.FindMyIPv4;
import mensajesSIP.ACKMessage;
import mensajesSIP.BusyHereMessage;
import mensajesSIP.ByeMessage;
import mensajesSIP.InviteMessage;
import mensajesSIP.NotFoundMessage;
import mensajesSIP.OKMessage;
import mensajesSIP.RegisterMessage;
import mensajesSIP.RequestTimeoutMessage;
import mensajesSIP.RingingMessage;
import mensajesSIP.SIPMessage;
import mensajesSIP.ServiceUnavailableMessage;
import mensajesSIP.TryingMessage;

public class ProxyTransactionLayer {
	// El proxy procesa cada INVITE en dos transacciones:
	// con A (llamante, lado servidor) y con B (llamado, lado cliente)
	private static final int IDLE = 0;
	private static final int CALLING = 1;
	private static final int PROCEEDING = 2;
	private static final int COMPLETED = 3;
	private static final int TERMINATED = 4;
	private static final String[] STATE_NAMES = { "IDLE", "CALLING", "PROCEEDING", "COMPLETED", "TERMINATED" };
	private static final int RETRANSMIT_MS = 200;
	private static final int TERMINATE_MS = 1000;
	// Mayor que los 10 s que espera el UA llamado antes de responder 408
	private static final int NO_ANSWER_MS = 15000;
	private int stateA = IDLE;
	private int stateB = IDLE;

	private ProxyUserLayer userLayer;
	private ProxyTransportLayer transportLayer;
	private boolean looseRouting;
	private String myVia;
	private final int myPort;

	// Contexto de transaccion B en estado COMPLETED (por si A termina antes que B)
	private static class CompletedBTransaction {
		final InviteMessage inviteB;
		final String addressB;
		final int portB;
		final Timer timer;

		CompletedBTransaction(InviteMessage inviteB, String addressB, int portB, Timer timer) {
			this.inviteB = inviteB;
			this.addressB = addressB;
			this.portB = portB;
			this.timer = timer;
		}
	}

	// Llamada en curso (callId == null: el proxy esta libre)
	private String callId = null;
	private String inviteCSeqNumber = null;
	private String byeCSeqNumber = null; // CSeq del BYE reenviado (loose-routing)
	private String callerUri = null;
	private String addressA;
	private int portA;
	private String addressB;
	private int portB;
	private InviteMessage inviteB; // INVITE reenviado a B (para construir el ACK si B responde con error)
	private SIPMessage lastResponseA; // respuesta de error enviada a A (se retransmite cada 200 ms)
	private Timer retransmitTimerA;
	private Timer terminateTimerA;
	private Timer terminateTimerB;
	private Timer noAnswerTimer; // B no da respuesta final (UA cerrado o inaccesible)
	private Map<String, CompletedBTransaction> completedBTransactions = new HashMap<String, CompletedBTransaction>();

	public ProxyTransactionLayer(int listenPort, boolean looseRouting, boolean debug, ProxyUserLayer userLayer)
			throws SocketException, UnknownHostException {
		this.userLayer = userLayer;
		this.looseRouting = looseRouting;
		this.transportLayer = new ProxyTransportLayer(listenPort, debug, this);
		this.myPort = listenPort;
		this.myVia = FindMyIPv4.findMyIPv4Address().getHostAddress() + ":" + listenPort;
	}

	public synchronized void onMessageReceived(SIPMessage sipMessage) throws IOException {
		if (sipMessage instanceof RegisterMessage) {
			userLayer.onRegisterReceived((RegisterMessage) sipMessage);
		} else if (sipMessage instanceof InviteMessage) {
			handleInvite((InviteMessage) sipMessage);
		} else if (sipMessage instanceof ACKMessage) {
			handleACKMessage((ACKMessage) sipMessage);
		} else if (sipMessage instanceof ByeMessage) {
			handleByeMessage((ByeMessage) sipMessage);
		} else if (sipMessage instanceof RingingMessage) {
			handleRinging((RingingMessage) sipMessage);
		} else if (sipMessage instanceof OKMessage) {
			handleOKMessage((OKMessage) sipMessage);
		} else if (sipMessage instanceof NotFoundMessage) {
			NotFoundMessage m = (NotFoundMessage) sipMessage;
			handleFailureFromB(m, m.getVias(), m.getCallId(), m.getcSeqStr(), m.getcSeqNumber(), m.getToName(),
					m.getToUri());
		} else if (sipMessage instanceof RequestTimeoutMessage) {
			RequestTimeoutMessage m = (RequestTimeoutMessage) sipMessage;
			handleFailureFromB(m, m.getVias(), m.getCallId(), m.getcSeqStr(), m.getcSeqNumber(), m.getToName(),
					m.getToUri());
		} else if (sipMessage instanceof BusyHereMessage) {
			BusyHereMessage m = (BusyHereMessage) sipMessage;
			handleFailureFromB(m, m.getVias(), m.getCallId(), m.getcSeqStr(), m.getcSeqNumber(), m.getToName(),
					m.getToUri());
		} else if (sipMessage instanceof ServiceUnavailableMessage) {
			ServiceUnavailableMessage m = (ServiceUnavailableMessage) sipMessage;
			handleFailureFromB(m, m.getVias(), m.getCallId(), m.getcSeqStr(), m.getcSeqNumber(), m.getToName(),
					m.getToUri());
		} else {
			System.err.println("Unexpected message, throwing away");
		}
	}

	public void send(SIPMessage sipMessage, String address, int port) throws IOException {
		transportLayer.send(sipMessage, address, port);
	}

	public void startListening() {
		transportLayer.startListening();
	}

	private void setStateA(int newState) {
		if (stateA != newState) {
			System.out.println("[A] Transaccion con A (llamante): " + STATE_NAMES[stateA] + " -> "
					+ STATE_NAMES[newState]);
			stateA = newState;
		}
	}

	private void setStateB(int newState) {
		if (stateB != newState) {
			System.out.println("[B] Transaccion con B (llamado): " + STATE_NAMES[stateB] + " -> "
					+ STATE_NAMES[newState]);
			stateB = newState;
		}
	}

	/** Comprueba Call-ID, metodo INVITE y numero CSeq frente al INVITE en curso. */
	private boolean isCurrentInviteResponse(String messageCallId, String cSeqStr, String cSeqNumber) {
		return callId != null && callId.equals(messageCallId) && "INVITE".equals(cSeqStr)
				&& Objects.equals(inviteCSeqNumber, cSeqNumber);
	}

	// El proxy queda libre al terminar la transaccion con A (sin loose-routing).
	// Si la transaccion con B sigue en COMPLETED, conserva su contexto hasta que venza su temporizador.
	private void callFinished() {
		if (callId != null && stateB == COMPLETED && inviteB != null && terminateTimerB != null) {
			completedBTransactions.put(callId,
					new CompletedBTransaction(inviteB, addressB, portB, terminateTimerB));
			terminateTimerB = null;
			stateB = IDLE;
			inviteB = null;
		}
		callId = null;
		inviteCSeqNumber = null;
		byeCSeqNumber = null;
		callerUri = null;
		System.out.println("Llamada finalizada en el proxy: proxy libre");
	}

	// ------------------------------------------------------------------
	// INVITE de A
	// ------------------------------------------------------------------

	private void handleInvite(InviteMessage invite) throws IOException {
		String[] origin = invite.getVias().get(0).split(":");

		if (callId != null) {
			if (callId.equals(invite.getCallId())) {
				System.err.println("Unexpected message, throwing away");
				return;
			}
			// Proxy ocupado: 503 sin generar una transaccion nueva
			System.out.println("Proxy ocupado: INVITE con distinto Call-ID -> 503 Service Unavailable");
			ServiceUnavailableMessage unavailable = new ServiceUnavailableMessage();
			unavailable.setVias(new ArrayList<String>(invite.getVias()));
			unavailable.setToName(invite.getToName());
			unavailable.setToUri(invite.getToUri());
			unavailable.setFromName(invite.getFromName());
			unavailable.setFromUri(invite.getFromUri());
			unavailable.setCallId(invite.getCallId());
			unavailable.setcSeqNumber(invite.getcSeqNumber());
			unavailable.setcSeqStr(invite.getcSeqStr());
			unavailable.setContentLength(0);
			transportLayer.send(unavailable, origin[0], Integer.parseInt(origin[1]));
			return;
		}

		// Llamada nueva
		stopTimers();
		stateA = IDLE;
		stateB = IDLE;
		lastResponseA = null;
		inviteB = null;
		callId = invite.getCallId();
		inviteCSeqNumber = invite.getcSeqNumber();
		callerUri = invite.getFromUri();
		addressA = origin[0];
		portA = Integer.parseInt(origin[1]);
		setStateA(PROCEEDING);

		// El proxy envia 100 Trying al llamante
		TryingMessage trying = new TryingMessage();
		trying.setVias(new ArrayList<String>(invite.getVias()));
		trying.setToName(invite.getToName());
		trying.setToUri(invite.getToUri());
		trying.setFromName(invite.getFromName());
		trying.setFromUri(invite.getFromUri());
		trying.setCallId(invite.getCallId());
		trying.setcSeqNumber(invite.getcSeqNumber());
		trying.setcSeqStr(invite.getcSeqStr());
		trying.setContentLength(0);
		transportLayer.send(trying, addressA, portA);

		userLayer.onInviteReceived(invite);
	}

	/** El TU decide reenviar el INVITE a B (ambos registrados), añadiendo Via y Record-Route si hay loose-routing. */
	public synchronized void forwardInviteToB(InviteMessage invite, String address, int port) throws IOException {
		addressB = address;
		portB = port;
		// IP por la que se llega al llamante; si esta en esta maquina (loopback), al llamado
		String remote = addressA.startsWith("127.") ? addressB : addressA;
		myVia = FindMyIPv4.findMyIPv4Address(remote).getHostAddress() + ":" + myPort;
		invite.addVia(myVia);
		if (looseRouting) {
			invite.setRecordRoute(myVia + ";lr"); // ;lr: loose routing (RFC 3261)
		}
		invite.setMaxForwards(invite.getMaxForwards() - 1);
		inviteB = invite;
		setStateB(CALLING);
		transportLayer.send(invite, addressB, portB);
		startNoAnswerTimer();
	}

	/** El TU responde con un error (404) al llamante: Completed, se espera el ACK. */
	public synchronized void sendFailureToA(SIPMessage response) throws IOException {
		lastResponseA = response;
		transportLayer.send(response, addressA, portA);
		setStateA(COMPLETED);
		startRetransmitTimerA();
		startTerminateTimerA();
	}

	// ------------------------------------------------------------------
	// Respuestas de B (se reenvian a A quitando la Via del proxy)
	// ------------------------------------------------------------------

	private void handleRinging(RingingMessage ringing) throws IOException {
		if (!isCurrentInviteResponse(ringing.getCallId(), ringing.getcSeqStr(), ringing.getcSeqNumber())
				|| (stateB != CALLING && stateB != PROCEEDING)) {
			System.err.println("Unexpected message, throwing away");
			return;
		}
		setStateB(PROCEEDING);
		ringing.getVias().remove(0);
		transportLayer.send(ringing, addressA, portA);
	}

	private void handleOKMessage(OKMessage ok) throws IOException {
		// Con loose-routing, el 200 OK al BYE atraviesa el proxy y libera la llamada
		if (looseRouting && callId != null && callId.equals(ok.getCallId()) && "BYE".equals(ok.getcSeqStr())
				&& Objects.equals(byeCSeqNumber, ok.getcSeqNumber())) {
			ok.getVias().remove(0);
			String[] origin = ok.getVias().get(0).split(":");
			transportLayer.send(ok, origin[0], Integer.parseInt(origin[1]));
			callFinished();
			return;
		}
		if (!isCurrentInviteResponse(ok.getCallId(), ok.getcSeqStr(), ok.getcSeqNumber())
				|| (stateB != CALLING && stateB != PROCEEDING)) {
			System.err.println("Unexpected message, throwing away");
			return;
		}
		// 200 OK: ambas transacciones del INVITE terminan.
		// Sin loose-routing el proxy queda libre; con loose-routing sigue en llamada hasta el 200 OK del BYE.
		setStateB(TERMINATED);
		ok.getVias().remove(0);
		transportLayer.send(ok, addressA, portA);
		setStateA(TERMINATED);
		stopTimers();
		if (!looseRouting) {
			callFinished();
		}
	}

	// 404 / 408 / 486 / 503 de B
	private void handleFailureFromB(SIPMessage response, ArrayList<String> vias, String messageCallId,
			String cSeqStr, String cSeqNumber, String toName, String toUri) throws IOException {
		if (!isCurrentInviteResponse(messageCallId, cSeqStr, cSeqNumber)) {
			CompletedBTransaction completed = completedBTransactions.get(messageCallId);
			if (completed != null && "INVITE".equals(cSeqStr)
					&& Objects.equals(completed.inviteB.getcSeqNumber(), cSeqNumber)) {
				// Retransmision de B tras liberar callId: se vuelve a enviar el ACK
				sendAckToB(completed.inviteB, completed.addressB, completed.portB, toName, toUri);
				return;
			}
			System.err.println("Unexpected message, throwing away");
			return;
		}
		if (stateB == CALLING || stateB == PROCEEDING) {
			stopNoAnswerTimer();
			sendAckToB(inviteB, addressB, portB, toName, toUri);
			setStateB(COMPLETED);
			startTerminateTimerB(messageCallId);
			vias.remove(0);
			sendFailureToA(response);
		} else if (stateB == COMPLETED) {
			// Retransmision de B: solo se repite el ACK
			sendAckToB(inviteB, addressB, portB, toName, toUri);
		} else {
			System.err.println("Unexpected message, throwing away");
		}
	}

	private void sendAckToB(InviteMessage targetInvite, String targetAddress, int targetPort, String toName,
			String toUri) throws IOException {
		ACKMessage ack = new ACKMessage();
		ack.setDestination(targetInvite.getDestination());
		ack.setVias(new ArrayList<String>(Arrays.asList(myVia)));
		ack.setMaxForwards(70);
		ack.setToName(toName);
		ack.setToUri(toUri);
		ack.setFromName(targetInvite.getFromName());
		ack.setFromUri(targetInvite.getFromUri());
		ack.setCallId(targetInvite.getCallId());
		ack.setcSeqNumber(targetInvite.getcSeqNumber());
		ack.setcSeqStr("ACK");
		ack.setContentLength(0);
		transportLayer.send(ack, targetAddress, targetPort);
	}

	// ------------------------------------------------------------------
	// ACK de A (a una respuesta de error o al 200 OK en loose-routing) y BYE
	// ------------------------------------------------------------------

	private void handleACKMessage(ACKMessage ack) throws IOException {
		if (callId != null && callId.equals(ack.getCallId()) && "ACK".equals(ack.getcSeqStr())
				&& Objects.equals(inviteCSeqNumber, ack.getcSeqNumber())) {
			if (stateA == COMPLETED) {
				stopRetransmitTimerA();
				stopTerminateTimerA();
				setStateA(TERMINATED);
				callFinished();
				return;
			}
			if (looseRouting && stateA == TERMINATED) {
				// ACK al 200 OK en loose-routing: elimina Route, añade Via y reenvia a B
				ack.setRoute(null);
				ack.addVia(myVia);
				ack.setMaxForwards(ack.getMaxForwards() - 1);
				transportLayer.send(ack, addressB, portB);
				return;
			}
		}
		System.err.println("Unexpected message, throwing away");
	}

	/** Reenvia el BYE entre A y B en modo loose-routing tras eliminar Route y añadir Via. */
	private void handleByeMessage(ByeMessage bye) throws IOException {
		if (!looseRouting || callId == null || !callId.equals(bye.getCallId())
				|| !"BYE".equals(bye.getcSeqStr())
				|| Integer.parseInt(bye.getcSeqNumber()) != Integer.parseInt(inviteCSeqNumber) + 1) {
			System.err.println("Unexpected message, throwing away");
			return;
		}
		byeCSeqNumber = bye.getcSeqNumber();
		bye.setRoute(null);
		bye.addVia(myVia);
		bye.setMaxForwards(bye.getMaxForwards() - 1);
		if (Objects.equals(bye.getFromUri(), callerUri)) {
			transportLayer.send(bye, addressB, portB);
		} else {
			transportLayer.send(bye, addressA, portA);
		}
	}

	// ------------------------------------------------------------------
	// Temporizadores
	// ------------------------------------------------------------------

	private void startNoAnswerTimer() {
		stopNoAnswerTimer();
		final Timer timer = new Timer(true);
		noAnswerTimer = timer;
		timer.schedule(new TimerTask() {
			@Override
			public void run() {
				onNoAnswerTimer(timer);
			}
		}, NO_ANSWER_MS);
	}

	// Sin respuesta final de B: se responde 408 a A y la llamada se libera con su ACK o tras 1 s
	private synchronized void onNoAnswerTimer(Timer timer) {
		if (timer != noAnswerTimer || (stateB != CALLING && stateB != PROCEEDING)) {
			return;
		}
		stopNoAnswerTimer();
		System.out.println("El llamado no responde: se envia 408 Request Timeout al llamante");
		setStateB(TERMINATED);
		RequestTimeoutMessage response = new RequestTimeoutMessage();
		ArrayList<String> vias = new ArrayList<String>(inviteB.getVias());
		vias.remove(0); // Via del proxy
		response.setVias(vias);
		response.setToName(inviteB.getToName());
		response.setToUri(inviteB.getToUri());
		response.setFromName(inviteB.getFromName());
		response.setFromUri(inviteB.getFromUri());
		response.setCallId(inviteB.getCallId());
		response.setcSeqNumber(inviteB.getcSeqNumber());
		response.setcSeqStr("INVITE");
		response.setContentLength(0);
		try {
			sendFailureToA(response);
		} catch (IOException e) {
			System.err.println(e.getMessage());
			callFinished();
		}
	}

	private void stopNoAnswerTimer() {
		if (noAnswerTimer != null) {
			noAnswerTimer.cancel();
			noAnswerTimer = null;
		}
	}

	private void startRetransmitTimerA() {
		stopRetransmitTimerA();
		final Timer timer = new Timer(true);
		retransmitTimerA = timer;
		timer.schedule(new TimerTask() {
			@Override
			public void run() {
				onRetransmitTimerA(timer);
			}
		}, RETRANSMIT_MS, RETRANSMIT_MS);
	}

	private synchronized void onRetransmitTimerA(Timer timer) {
		if (timer != retransmitTimerA || stateA != COMPLETED) {
			return;
		}
		try {
			transportLayer.send(lastResponseA, addressA, portA);
		} catch (IOException e) {
			System.err.println(e.getMessage());
		}
	}

	private void startTerminateTimerA() {
		stopTerminateTimerA();
		final Timer timer = new Timer(true);
		terminateTimerA = timer;
		timer.schedule(new TimerTask() {
			@Override
			public void run() {
				onTerminateTimerA(timer);
			}
		}, TERMINATE_MS);
	}

	private synchronized void onTerminateTimerA(Timer timer) {
		if (timer != terminateTimerA || stateA != COMPLETED) {
			return;
		}
		stopRetransmitTimerA();
		setStateA(TERMINATED);
		callFinished();
	}

	private void startTerminateTimerB(final String targetCallId) {
		stopTerminateTimerB();
		final Timer timer = new Timer(true);
		terminateTimerB = timer;
		timer.schedule(new TimerTask() {
			@Override
			public void run() {
				onTerminateTimerB(timer, targetCallId);
			}
		}, TERMINATE_MS);
	}

	private synchronized void onTerminateTimerB(Timer timer, String targetCallId) {
		CompletedBTransaction completed = completedBTransactions.get(targetCallId);
		if (completed != null && completed.timer == timer) {
			completedBTransactions.remove(targetCallId);
			System.out.println("[B] Transaccion con B (llamado): COMPLETED -> TERMINATED");
			return;
		}
		if (timer != terminateTimerB || stateB != COMPLETED) {
			return;
		}
		setStateB(TERMINATED);
	}

	private void stopRetransmitTimerA() {
		if (retransmitTimerA != null) {
			retransmitTimerA.cancel();
			retransmitTimerA = null;
		}
	}

	private void stopTerminateTimerA() {
		if (terminateTimerA != null) {
			terminateTimerA.cancel();
			terminateTimerA = null;
		}
	}

	private void stopTerminateTimerB() {
		if (terminateTimerB != null) {
			terminateTimerB.cancel();
			terminateTimerB = null;
		}
	}

	private void stopTimers() {
		stopNoAnswerTimer();
		stopRetransmitTimerA();
		stopTerminateTimerA();
		stopTerminateTimerB();
	}
}
