package ai.llm.adapter.impl;

import ai.openai.pojo.ChatCompletionRequest;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class DoubaoAdapter extends OpenAIStandardAdapter {
    @Override
    public String getApiAddress() {
        if (apiAddress == null) {
            apiAddress = "https://ark.cn-beijing.volces.com/api/v3/chat/completions";
        }
        return apiAddress;
    }

    @Override
    protected String buildRequestJson(ChatCompletionRequest request) {
        JsonObject payload = new JsonParser().parse(super.buildRequestJson(request)).getAsJsonObject();
        if (alias != null && request.getModel() != null) {
            for (String pair : alias.split(",")) {
                String[] mapping = pair.split("=", 2);
                if (mapping.length == 2 && request.getModel().equals(mapping[0].trim())) {
                    payload.addProperty("model", mapping[1].trim());
                    break;
                }
            }
        }
        if (!Boolean.TRUE.equals(request.getStream())) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "disabled");
            payload.add("thinking", thinking);
        }
        return payload.toString();
    }

    @Override
    protected void setDefaultField(ChatCompletionRequest request) {
        super.setDefaultField(request);
        if (Boolean.TRUE.equals(function) || function == null) {
            request.setTool_choice("auto");
        }
    }

}