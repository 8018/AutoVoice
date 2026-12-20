package review

import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.voicecore.CloudConfig
import kotlinx.coroutines.CoroutineScope

// Compiled only against the selected device snapshot.
fun connection(cfg: CloudConfig, scope: CoroutineScope, offer: Boolean) =
    if (offer) GatewayConnectionOwner(cfg, scope, turnTerminal = true)
    else GatewayConnectionOwner(cfg, scope)
