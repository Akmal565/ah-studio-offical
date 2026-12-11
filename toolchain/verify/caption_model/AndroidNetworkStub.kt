package android.net

class Network
class NetworkCapabilities(var internet: Boolean = true, var validated: Boolean = true) {
  companion object { const val NET_CAPABILITY_INTERNET = 12; const val NET_CAPABILITY_VALIDATED = 16 }
  fun hasCapability(capability: Int): Boolean = when (capability) {
    NET_CAPABILITY_INTERNET -> internet
    NET_CAPABILITY_VALIDATED -> validated
    else -> false
  }
}
class ConnectivityManager {
  var activeNetwork: Network? = null
  var isActiveNetworkMetered = false
  fun getNetworkCapabilities(network: Network): NetworkCapabilities? = NetworkCapabilities()
}
