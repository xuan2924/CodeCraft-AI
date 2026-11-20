package ai.codecraft.modules.copilot.model.dto;

public record CopilotToolExecutionDTO(boolean waiting, String body, String code, String revision, String path, String digest) {
    public CopilotToolExecutionDTO {
        if (waiting != (body == null) || waiting != (code == null)) throw new IllegalArgumentException("Incomplete tool result");
    }
    public static CopilotToolExecutionDTO suspended() { return new CopilotToolExecutionDTO(true, null, null, null, null, null); }
    public static CopilotToolExecutionDTO completed(String code, String body) { return new CopilotToolExecutionDTO(false, body, code, null, null, null); }
    public ToolOutcome outcome() {
        return waiting ? new ToolOutcome.Suspended() : new ToolOutcome.Completed(ToolOutcome.classifyCode(code), body, "REVISION_CONFLICT".equals(code), revision, path, digest);
    }
    @Override public String toString() { return "CopilotToolExecutionDTO[waiting=" + waiting + ", content=redacted]"; }
}
