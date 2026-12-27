package com.autovoice.business.navigation.map

import com.autovoice.business.navigation.InTripEditing

internal class ParserBypass {
    fun onMapSelection(editing: InTripEditing, label: String) =
        editing.accept(editing.capture(), label, null)
}
