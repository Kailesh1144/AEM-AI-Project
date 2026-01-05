package com.example.core.servlets;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.sling.api.SlingHttpServletRequest;
import org.apache.sling.api.SlingHttpServletResponse;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.resource.ValueMap;
import org.apache.sling.api.servlets.SlingAllMethodsServlet;
import org.osgi.service.component.annotations.Component;

import javax.servlet.Servlet;
import java.io.IOException;
import java.util.*;

@Component(
        service = Servlet.class,
        property = {
                "sling.servlet.paths=/bin/ai/intent",
                "sling.servlet.methods=POST"
        }
)
public class IntentServlet extends SlingAllMethodsServlet {

    private final ObjectMapper mapper = new ObjectMapper();

    // --------- AI CONFIG (POC only — move to OSGi later) -----------
    private static final String AI_API_KEY = "AIzaSyBnQgjvxFm6BFmcN9RCSiUyCHp0Nf3o_ns";
    // other api use this 1)     AIzaSyBnQgjvxFm6BFmcN9RCSiUyCHp0Nf3o_ns
    // 2) AIzaSyDZNdzghAH3BULsgu9oBkx7gqif1fDV8hs
    private static final String AI_URL     = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent";
    //https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent
    //previously used https://generativelanguage.googleapis.com/v1/models/gemini-1.5-flash:generateContent

    @Override
    protected void doPost(SlingHttpServletRequest request,
                          SlingHttpServletResponse response) throws IOException {

        Map<String, Object> body = mapper.readValue(request.getInputStream(), Map.class);

        String command  = (String) body.get("command");
        String pagePath = (String) body.get("pagePath");

        Map<String, Object> result = new HashMap<>();
        result.put("pagePath", pagePath);
        result.put("originalCommand", command);

        if (command == null || pagePath == null) {
            result.put("action", "invalid");
            writeJson(response, result);
            return;
        }

        try {
            // ----------- 1) Ask AI to interpret the command -----------
            String prompt =
                    "You are helping edit an AEM webpage.\n\n" +
                            "User said: \"" + command + "\".\n\n" +
                            "Your job:\n" +
                            "- Decide WHAT the user wants changed\n" +
                            "- Decide WHAT it should become\n\n" +
                            "Return ONLY this JSON (no markdown, no explanations):\n" +
                            "{ \"action\": \"update-text\", \"keyword\": \"<thing to change>\", \"value\": \"<new text>\" }\n\n" +
                            "Rules:\n" +
                            "- If the user is talking about the page title or page description, set keyword to: title or description.\n" +
                            "- If the user is changing visible text, keyword must be the exact phrase as it currently appears on the page.\n" +
                            "- Do not invent text. Do not add comments.";



            String aiRaw = callAI(prompt);
            System.out.println("AI response: " + aiRaw);

            // -------- Parse Gemini response --------
            Map<String, Object> ai = mapper.readValue(aiRaw, Map.class);

            String generatedText = "";

            try {
                List<?> candidates = (List<?>) ai.get("candidates");
                if (candidates != null && !candidates.isEmpty()) {

                    Map<?, ?> first = (Map<?, ?>) candidates.get(0);
                    Map<?, ?> content = (Map<?, ?>) first.get("content");

                    List<?> parts = (List<?>) content.get("parts");
                    if (parts != null && !parts.isEmpty()) {

                        Map<?, ?> firstPart = (Map<?, ?>) parts.get(0);
                        generatedText = (String) firstPart.get("text");
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException("Failed parsing Gemini JSON: " + aiRaw, e);
            }

            System.out.println("AI TEXT RAW: " + generatedText);

// cleanup markdown fencing
            generatedText = generatedText
                    .replace("```json", "")
                    .replace("```", "")
                    .trim();

            System.out.println("AI TEXT CLEAN: " + generatedText);

            Map<String, Object> parsed = mapper.readValue(generatedText, Map.class);

            String keyword = (String) parsed.get("keyword");
            String newValue = (String) parsed.get("value");

            if (keyword == null || newValue == null) {
                result.put("action", "could-not-parse");
                writeJson(response, result);
                return;
            }

            // ---------- SMART FIELD MAPPING ----------
            String normalizedKeyword = keyword.toLowerCase();
            String normalizedCommand = command.toLowerCase();

            // 1) Try AI-detected keyword first
            String fieldName = SPECIAL_FIELDS.get(normalizedKeyword);

            // 2) If not found, try matching based on the command text
            if (fieldName == null) {
                for (String key : SPECIAL_FIELDS.keySet()) {
                    if (normalizedCommand.contains(key)) {
                        fieldName = SPECIAL_FIELDS.get(key);
                        break;
                    }
                }
            }

            if (fieldName != null) {
                ResourceResolver resolver = request.getResourceResolver();
                Resource pageContent = resolver.getResource(pagePath + "/jcr:content");

                if (pageContent != null) {
                    result.put("action", "update-text");
                    result.put("resourcePath", pageContent.getPath());
                    result.put("field", fieldName);
                    result.put("value", newValue);
                    result.put("originalValue", keyword);
                    writeJson(response, result);
                    return;
                }
            }



            // ----------- 2) Search page for matching component -----------
            ResourceResolver resolver = request.getResourceResolver();
            Resource page = resolver.getResource(pagePath);

            Resource hit = findComponentContaining(page, keyword);

            if (hit == null) {
                result.put("action", "target-not-found");
                writeJson(response, result);
                return;
            }

            // ----------- 3) Choose best property to edit -----------
            ValueMap vm = hit.getValueMap();
            String matchedField = "text";

            List<String> prioritizedFields = Arrays.asList(
                    "jcr:title",
                    "pretitle",
                    "jcr:description",
                    "text"
            );

            for (String key : prioritizedFields) {
                if (vm.containsKey(key)) {
                    Object val = vm.get(key);
                    if (val instanceof String &&
                            ((String) val).toLowerCase().contains(keyword.toLowerCase())) {
                        matchedField = key;
                        break;
                    }
                }
            }

            // ----------- 4) Build AI intent result -----------
            result.put("action", "update-text");
            result.put("resourcePath", hit.getPath());
            result.put("field", matchedField);
            result.put("value", newValue);
            result.put("originalValue", keyword);

            writeJson(response, result);

        } catch (Exception e) {
            e.printStackTrace();
            response.setStatus(500);
            result.put("action", "error");
            result.put("message", e.getMessage());
            writeJson(response, result);
        }
    }

    // ----------- AI HTTP CALL (Java 11 safe) ----------------
    private String callAI(String prompt) throws Exception {

        String urlStr = AI_URL + "?key=" + AI_API_KEY;

        java.net.URL url = new java.net.URL(urlStr);
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();

        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);

        String body = String.format(
                "{ \"contents\": [ { \"parts\": [ { \"text\": \"%s\" } ] } ] }",
                prompt.replace("\"", "\\\"")
        );

        conn.getOutputStream().write(body.getBytes());

        int status = conn.getResponseCode();

        java.io.InputStream stream =
                (status >= 200 && status < 300)
                        ? conn.getInputStream()
                        : conn.getErrorStream();

        String response = new String(stream.readAllBytes());

        System.out.println("Gemini status: " + status);
        System.out.println("Gemini payload: " + response);

        if (status >= 300) {
            throw new RuntimeException("Gemini error: " + response);
        }

        return response;

    }


    // ----------- Component search ----------------
    private Resource findComponentContaining(Resource root, String keyword) {

        if (root == null) return null;

        for (Resource child : root.getChildren()) {
            ValueMap vm = child.getValueMap();

            for (String key : vm.keySet()) {
                Object val = vm.get(key);

                if (val instanceof String &&
                        ((String) val).toLowerCase().contains(keyword.toLowerCase())) {
                    return child;
                }
            }

            Resource deeper = findComponentContaining(child, keyword);
            if (deeper != null) return deeper;
        }

        return null;
    }

    private void writeJson(SlingHttpServletResponse response, Object data) throws IOException {
        response.setContentType("application/json");
        mapper.writeValue(response.getWriter(), data);
    }

    private Map<String, String> SPECIAL_FIELDS = Map.of(
            "title", "jcr:title",
            "page title", "jcr:title",
            "description", "jcr:description",
            "page description", "jcr:description"
    );

}
