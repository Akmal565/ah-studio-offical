package android.net

class Network
class NetworkCapabilities {
  companion object { const val NET_CAPABILITY_INTERNET = 12; const val NET_CAPABILITY_VALIDATED = 16 }
  fun hasCapability(capability: Int): Boolean = true
}
class ConnectivityManager {
  var activeNetwork: Network? = null
  var isActiveNetworkMetered = false
  fun getNetworkCapabilities(network: Network): NetworkCapabilities? = NetworkCapabilities()
}
