package sipServlet;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

import javax.xml.bind.JAXBContext;
import javax.xml.bind.JAXBException;
import javax.xml.bind.Unmarshaller;
import javax.xml.bind.ValidationEvent;
import javax.xml.bind.ValidationEventHandler;

/** Lee y valida users.xml (descriptor de despliegue simplificado). */
public class UsersServletReader {

	/** Devuelve el mapa URI del usuario (en minusculas) -> nombre de la clase Servlet. */
	public static Map<String, String> load() throws Exception {
		Users users;
		try (InputStream xml = UsersServletReader.class.getResourceAsStream("users.xml")) {
			if (xml == null) {
				throw new IllegalStateException("No se encuentra sipServlet/users.xml en el classpath");
			}
			Unmarshaller unmarshaller = JAXBContext.newInstance(Users.class).createUnmarshaller();
			// Por defecto JAXB ignora etiquetas y atributos desconocidos: aqui se rechazan
			unmarshaller.setEventHandler(new ValidationEventHandler() {
				@Override
				public boolean handleEvent(ValidationEvent event) {
					System.err.println("users.xml, linea " + event.getLocator().getLineNumber() + ": "
							+ event.getMessage());
					return false;
				}
			});
			users = (Users) unmarshaller.unmarshal(xml);
		} catch (JAXBException e) {
			Throwable cause = e.getLinkedException() != null ? e.getLinkedException() : e;
			throw new IllegalStateException("users.xml mal formado: " + cause.getMessage(), e);
		}

		Map<String, String> servlets = new HashMap<String, String>();
		if (users.getListUsers() == null) {
			return servlets;
		}
		for (User user : users.getListUsers()) {
			String id = user.getId();
			if (id == null || !id.matches("sip:\\w+@[\\w\\.]+")) {
				throw new IllegalStateException("users.xml: id de usuario no valido: " + id);
			}
			if (user.getServletClass() == null || user.getServletClass().getName() == null) {
				throw new IllegalStateException("users.xml: falta Servlet-class name para " + id);
			}
			String className = user.getServletClass().getName();
			Class<?> servletClass;
			try {
				servletClass = Class.forName(className);
			} catch (ClassNotFoundException e) {
				throw new IllegalStateException("users.xml: no existe la clase " + className, e);
			}
			if (!SIPServletInterface.class.isAssignableFrom(servletClass)) {
				throw new IllegalStateException("users.xml: " + className + " no implementa SIPServletInterface");
			}
			if (servlets.put(id.toLowerCase(), className) != null) {
				throw new IllegalStateException("users.xml: usuario repetido " + id);
			}
		}
		return servlets;
	}

	public static void main(String[] args) {
		try {
			System.out.println(load());
		} catch (Exception e) {
			System.err.println(e.getMessage());
		}
	}
}
