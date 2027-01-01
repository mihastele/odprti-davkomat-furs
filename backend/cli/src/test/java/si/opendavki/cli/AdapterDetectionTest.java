package si.opendavki.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.BrokerAdapters;
import si.opendavki.broker.StatementSource;

/** A file is imported without naming the broker only if exactly one adapter claims its header. */
class AdapterDetectionTest {
    private static final Map<String, String> HEADERS = Map.of(
            "trading212", "Action,Time (UTC),ISIN,Ticker,Name,Notes,ID,No. of shares,Price / share,Currency (Price / share),Exchange rate,Total,Currency (Total)\n",
            "revolut", "Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate\n",
            "traderepublic", "\"datetime\",\"date\",\"account_type\",\"category\",\"type\",\"asset_class\",\"name\",\"symbol\",\"shares\",\"price\",\"amount\",\"fee\",\"tax\",\"currency\"\n",
            "degiro", "Date,Time,Product,ISIN,Reference exchange,Venue,Quantity,Price,,Local value,,Value EUR,Exchange rate,Order ID\n",
            "lightyear", "Date,Reference,Ticker,ISIN,Type,Quantity,CCY,Price/share,Gross Amount,FX Rate,Fee,Net Amt.,Tax Amt.\n",
            "ibkr-flex", "<FlexQueryResponse queryName=\"q\" type=\"AF\"></FlexQueryResponse>\n");

    @Test void everyBrokerIsFoundAndOnlyByItsOwnAdapter() {
        HEADERS.forEach((id, header) -> {
            StatementSource source = StatementSource.ofText("sample.csv", header);
            List<String> claiming = BrokerAdapters.all().stream().filter(a -> a.accepts(source)).map(BrokerAdapter::id).toList();
            assertEquals(List.of(id), claiming, header);
        });
    }

    @Test void allAdaptersAreRegistered() {
        assertEquals(List.of("degiro", "etoro", "generic", "ibkr", "ibkr-flex", "lightyear", "n26", "revolut", "saxo", "traderepublic",
                "trading212", "xtb"), BrokerAdapters.all().stream().map(BrokerAdapter::id).sorted().toList());
    }
}
