package com.laundry.device.link;

import com.laundry.device.DeviceInbound;
import com.laundry.device.DeviceRegistry;
import com.laundry.device.MqttAccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** G46: xóa một bo đang kết nối rồi bo chào lại ngay thì phải bắt tay như bo mới, không cần rút nguồn. */
class ForgottenBoardHelloTest {

    private static final String ID = "ESP-AABBCCDDEEFF";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DeviceRegistry registry = mock(DeviceRegistry.class);
    private final DeviceLinkHub hub = new DeviceLinkHub(provider(registry), provider(mock(DeviceInbound.class)),
            provider(mock(MqttAccountService.class)), JSON);
    private final List<String> channels = new ArrayList<>();
    private final List<JsonNode> sent = new ArrayList<>();
    private final DeviceConnection board = new DeviceConnection() {
        @Override
        public String deviceId() {
            return ID;
        }

        @Override
        public void send(String channel, String json) {
            channels.add(channel);
            sent.add(JSON.readTree(json));
        }
    };

    @Test
    void theBoardCanSayHelloAgainRightAfterItWasForgotten() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keys = g.generateKeyPair();
        when(registry.onHello(eq(ID), any(), any(), any(), any(), any())).thenReturn(DeviceRegistry.HelloResult.OK);
        when(registry.linkState(ID)).thenReturn(LinkState.of(LinkState.State.VERIFIED, ID));
        hub.connected(board);
        handshake(keys);
        assertThat(hub.isConnected(ID)).isTrue();

        when(registry.linkState(ID)).thenReturn(LinkState.of(LinkState.State.HELLO_REQUIRED, ID));
        hub.linkChanged(ID);
        assertThat(last().path("state").asString()).isEqualTo("HELLO_REQUIRED");
        assertThat(hub.isConnected(ID)).isFalse();

        when(registry.linkState(ID)).thenReturn(LinkState.of(LinkState.State.PENDING, ID));
        handshake(keys);
        assertThat(last().path("state").asString()).isEqualTo("PENDING");
        assertThat(hub.isConnected(ID)).isTrue();
    }

    private void handshake(KeyPair keys) throws Exception {
        hub.frameReceived(board, DeviceFrame.HELLO, "{\"deviceId\":\"" + ID + "\",\"firmwareVersion\":\"1\",\"deviceType\":"
                + "\"WASHER\",\"publicKey\":\"" + Base64.getEncoder().encodeToString(point((ECPublicKey) keys.getPublic())) + "\"}");
        assertThat(channels.get(channels.size() - 1)).isEqualTo(DeviceFrame.CHALLENGE);
        String nonce = last().path("nonce").asString();
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(keys.getPrivate());
        s.update(DeviceKeys.challengeMessage(ID, nonce).getBytes(StandardCharsets.UTF_8));
        hub.frameReceived(board, DeviceFrame.PROOF, "{\"nonce\":\"" + nonce + "\",\"signature\":\""
                + Base64.getEncoder().encodeToString(s.sign()) + "\"}");
    }

    private JsonNode last() {
        return sent.get(sent.size() - 1);
    }

    private static byte[] point(ECPublicKey key) {
        byte[] out = new byte[65];
        out[0] = 4;
        put(key.getW().getAffineX(), out, 1);
        put(key.getW().getAffineY(), out, 33);
        return out;
    }

    private static void put(BigInteger v, byte[] out, int offset) {
        byte[] b = v.toByteArray();
        int start = Math.max(0, b.length - 32);
        System.arraycopy(b, start, out, offset + 32 - (b.length - start), b.length - start);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getObject()).thenReturn(bean);
        return p;
    }
}
