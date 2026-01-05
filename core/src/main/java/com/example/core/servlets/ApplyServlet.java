package com.example.core.servlets;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.sling.api.SlingHttpServletRequest;
import org.apache.sling.api.SlingHttpServletResponse;
import org.apache.sling.api.resource.*;
import org.apache.sling.api.servlets.SlingAllMethodsServlet;
import org.osgi.service.component.annotations.Component;

import javax.jcr.Session;
import javax.jcr.version.VersionManager;
import javax.servlet.Servlet;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

@Component(
        service = Servlet.class,
        property = {
                "sling.servlet.paths=/bin/ai/apply",
                "sling.servlet.methods=POST"
        }
)
public class ApplyServlet extends SlingAllMethodsServlet {

    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    protected void doPost(SlingHttpServletRequest request,
                          SlingHttpServletResponse response) throws IOException {

        Map<String, Object> body = mapper.readValue(request.getInputStream(), Map.class);

        String resourcePath = (String) body.get("resourcePath");
        String field = (String) body.get("field");
        String value = (String) body.get("value");

        ResourceResolver resolver = request.getResourceResolver();
        Resource resource = resolver.getResource(resourcePath);

        if (resource == null) {
            write(response, "resource-not-found");
            return;
        }

        // ----- Versioning (optional for rollback) -----
        Session session = resolver.adaptTo(Session.class);
        try {
            javax.jcr.Node node = session.getNode(resourcePath);
            if (!node.isNodeType("mix:versionable")) {
                node.addMixin("mix:versionable");
                session.save();
            }
            session.getWorkspace().getVersionManager().checkpoint(resourcePath);
        } catch (Exception e) {
            e.printStackTrace();
        }

        // ----- Update content -----
        ModifiableValueMap map = resource.adaptTo(ModifiableValueMap.class);
        String current = map.get(field, "");
        String original = (String) body.get("originalValue");

        // ⭐ SMART FIELD: overwrite page-level properties (title/description)
        if ("title".equalsIgnoreCase(original) ||
                "page title".equalsIgnoreCase(original) ||
                "description".equalsIgnoreCase(original) ||
                "page description".equalsIgnoreCase(original)) {

            map.put(field, value);   // simply set the new value

        }

        else if (current != null && !current.isEmpty()) {

            if (original != null && !original.isBlank()) {

                if (current.toLowerCase().contains(original.toLowerCase())) {
                    String updated = current.replaceAll(
                            "(?i)" + java.util.regex.Pattern.quote(original),
                            value
                    );
                    map.put(field, updated);

                } else {
                    String[] words = original.split("\\s+");
                    for (int len = words.length; len >= 1; len--) {
                        String candidate = String.join(" ", Arrays.copyOf(words, len));
                        if (current.toLowerCase().contains(candidate.toLowerCase())) {
                            String updated = current.replaceAll(
                                    "(?i)" + java.util.regex.Pattern.quote(candidate),
                                    value
                            );
                            map.put(field, updated);
                            break;
                        }
                    }
                }

            } else {
                map.put(field, current);
            }

        } else {
            map.put(field, value);
        }

        resolver.commit();
        write(response, "ok");
    }


    private void write(SlingHttpServletResponse response, String msg) throws IOException {
        response.setContentType("application/json");
        response.getWriter().write("{\"status\":\"" + msg + "\"}");
    }
}

