package jraft.server;

import static org.assertj.core.api.Assertions.assertThat;

import jraft.sim.ClientReply;
import jraft.sim.ClientRequest;
import jraft.sim.KvCommand;
import org.junit.jupiter.api.Test;

class ClientWireTest {
    @Test
    void requestsAndRepliesRoundTrip() {
        ClientRequest put = new ClientRequest(7, 3, KvCommand.Operation.PUT, "k1", "välue");
        ClientRequest get = new ClientRequest(7, 4, KvCommand.Operation.GET, "k1", null);
        assertThat(ClientWire.decodeRequest(ClientWire.encode(put))).isEqualTo(put);
        assertThat(ClientWire.decodeRequest(ClientWire.encode(get))).isEqualTo(get);
        ClientReply ok = new ClientReply(7, 4, ClientReply.Status.OK, "v", 2);
        ClientReply wrong = new ClientReply(7, 4, ClientReply.Status.WRONG_LEADER, null, null);
        assertThat(ClientWire.decodeReply(ClientWire.encode(ok))).isEqualTo(ok);
        assertThat(ClientWire.decodeReply(ClientWire.encode(wrong))).isEqualTo(wrong);
    }
}
