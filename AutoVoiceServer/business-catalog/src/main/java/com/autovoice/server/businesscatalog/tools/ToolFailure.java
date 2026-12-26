package com.autovoice.server.businesscatalog.tools;


/** Tool failure whose public message can be returned to the agent. */
public class ToolFailure extends RuntimeException {
    public ToolFailure(String message) { super(message); }
    public ToolFailure(String message, Throwable cause) { super(message, cause); }
}
