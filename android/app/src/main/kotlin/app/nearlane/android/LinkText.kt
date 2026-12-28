package app.nearlane.android

import app.nearlane.core.Link
import app.nearlane.core.LinkState
import app.nearlane.core.Why

/** The one place that says what the connection is doing. The notification and the home screen both use it. */
class LinkText(val title: String, val detail: String? = null) {
    companion object {
        fun of(state: LinkState): LinkText {
            val mac = state.trust.mac?.name ?: return LinkText(if (state.trust.owedUnpair.isEmpty()) "Not paired" else "Finishing unpairing")
            val link = state.link
            return if (link is Link.Connected) LinkText("Connected to $mac")
            else if (link is Link.Waiting) of(link.why, mac)
            else LinkText("Connecting to $mac")
        }

        fun of(why: Why, mac: String): LinkText = when (why) {
            Why.NO_NETWORK -> LinkText("Not on Wi-Fi", "Join the Wi-Fi that $mac uses and Nearlane reconnects.")
            Why.OTHER_NETWORK -> LinkText("On a different network", "$mac isn't on this Wi-Fi. Nearlane reconnects when both are on the same one.")
            Why.NO_ANSWER -> LinkText("Can't reach $mac", "It may be asleep, turned off or on another network. Nearlane keeps looking.")
            Why.NOT_RUNNING -> LinkText("Nearlane isn't open on $mac", "The Mac seems to be on. Open Nearlane there to reconnect.")
            Why.MAC_ASLEEP -> LinkText("$mac is asleep", "Nearlane reconnects after it wakes.")
            Why.MAC_QUIT -> LinkText("Nearlane is closed on $mac", "Open it on the Mac to reconnect.")
            Why.BLOCKED -> LinkText("Something on this phone blocks the connection", "Usually it's a VPN or firewall app. Allow local network access there, or turn it off.")
            Why.UPDATE_PHONE -> LinkText("Update Nearlane on this phone", "$mac has a newer version that can't talk to this one. The pairing is kept.")
            Why.UPDATE_MAC -> LinkText("Update Nearlane on $mac", "This phone has a newer version that can't talk to that one. The pairing is kept.")
            Why.REFUSED -> LinkText("$mac refused the connection", "Quit Nearlane on the Mac and open it again. If that doesn't help, unpair and pair again.")
        }
    }
}
