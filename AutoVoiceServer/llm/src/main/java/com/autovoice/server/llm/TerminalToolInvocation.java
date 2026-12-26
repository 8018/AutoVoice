package com.autovoice.server.llm;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;
import java.util.Optional;

/** Optional completion policy owned by the model adapter, separate from tool execution. */
public interface TerminalToolInvocation extends FunctionTool.ToolCapability.Invocation {
    Optional<Reply> terminal();
}
