package app.pricewatch.data.balance

import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.source.Http
import app.pricewatch.data.source.LenientJson
import java.time.LocalDate
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Daily exchange rates from Frankfurter (https://frankfurter.dev): the European Central Bank's
 * reference rates, free and without a key. Published on working days only.
 */
class ExchangeRates(private val http: Http) {

  /**
   * For each working day from [from] to [to], how many units of each currency one [base] buys. One
   * request covers every currency and day. Throws [DataException] when the rates cannot be read.
   */
  suspend fun daily(base: String, from: LocalDate, to: LocalDate): Map<LocalDate, Map<String, Double>> {
    val response = http.get("$URL/$from..$to", listOf("base" to base))
    if (response.code != 200) throw DataException(ErrorKind.SERVER, "Exchange rates answered ${response.code}")
    return try {
      val rates = LenientJson.parseToJsonElement(response.body).jsonObject["rates"]?.jsonObject ?: JsonObject(emptyMap())
      rates.entries.associate { (date, perCurrency) ->
        LocalDate.parse(date) to
          perCurrency.jsonObject.mapNotNull { (code, value) -> value.jsonPrimitive.doubleOrNull?.let { code to it } }.toMap()
      }
    } catch (e: SerializationException) {
      throw DataException(ErrorKind.SERVER, "Unreadable exchange rates", e)
    } catch (e: IllegalArgumentException) {
      throw DataException(ErrorKind.SERVER, "Unreadable exchange rates", e)
    } catch (e: java.time.format.DateTimeParseException) {
      throw DataException(ErrorKind.SERVER, "Unreadable exchange rates", e)
    }
  }

  companion object {
    const val URL = "https://api.frankfurter.dev/v1"

    /** Stablecoins count as the currency they track. */
    fun normalize(currency: String?): String? =
      when (val code = currency?.uppercase()) {
        null, "" -> null
        "USDC", "USDT", "DAI", "PYUSD" -> "USD"
        "EURC" -> "EUR"
        else -> code
      }
  }
}
