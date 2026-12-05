package com.eomm.backend.analyze;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Resolves a validated custom name through its public Steam Community XML profile. */
final class SteamProfileResolver {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    private SteamProfileResolver() {}

    static String resolve(String name) {
        var request = HttpRequest.newBuilder(URI.create("https://steamcommunity.com/id/" + name + "/?xml=1"))
                .timeout(Duration.ofSeconds(5)).GET().build();
        try {
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                throw notFound();
            }
            if (response.statusCode() != 200) {
                throw new UnavailableException(null);
            }
            return readProfile(response.body());
        } catch (IOException exception) {
            throw new UnavailableException(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new UnavailableException(exception);
        }
    }

    static String readProfile(String xml) {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            var reader = factory.createXMLStreamReader(new StringReader(xml));
            try {
                int depth = 0;
                String root = "";
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        depth++;
                        String element = reader.getLocalName();
                        if (depth == 1) {
                            root = element;
                        } else if (depth == 2 && "profile".equals(root) && "steamID64".equals(element)) {
                            String id = reader.getElementText().strip();
                            if (id.matches("[0-9]{17}")) {
                                return id;
                            }
                            break;
                        } else if (depth == 2 && "response".equals(root) && "error".equals(element)) {
                            if ("The specified profile could not be found.".equals(reader.getElementText().strip())) {
                                throw notFound();
                            }
                            break;
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        depth--;
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException exception) {
            throw new UnavailableException(exception);
        }
        throw new UnavailableException(null);
    }

    private static IllegalArgumentException notFound() {
        return new IllegalArgumentException("Steam could not find that custom profile. Check the name in the profile URL.");
    }

    static final class UnavailableException extends RuntimeException {
        UnavailableException(Exception cause) {
            super("Steam Community could not resolve the profile. Try a numeric Steam ID or try again later.", cause);
        }
    }
}
