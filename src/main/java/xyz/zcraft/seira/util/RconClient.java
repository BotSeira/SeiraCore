package xyz.zcraft.seira.util;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class RconClient implements AutoCloseable {
    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private int requestId = 0;

    public RconClient(String host, int port) throws IOException {
        socket = new Socket(host, port);
        socket.setSoTimeout(5000);

        in = new DataInputStream(socket.getInputStream());
        out = new DataOutputStream(socket.getOutputStream());
    }

    private int sendPacket(int type, String payload) throws IOException {
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        int id = ++requestId;

        ByteBuffer buffer = ByteBuffer.allocate(data.length + 14)
                .order(ByteOrder.LITTLE_ENDIAN);

        buffer.putInt(data.length + 10);
        buffer.putInt(id);
        buffer.putInt(type);
        buffer.put(data);
        buffer.putShort((short) 0);

        out.write(buffer.array());
        out.flush();

        return id;
    }

    private Packet readPacket() throws IOException {
        int length = Integer.reverseBytes(in.readInt());

        if (length < 10 || length > 1024 * 1024)
            throw new IOException("Invalid packet length: " + length);

        byte[] data = new byte[length];
        in.readFully(data);

        ByteBuffer buffer = ByteBuffer.wrap(data)
                .order(ByteOrder.LITTLE_ENDIAN);

        int id = buffer.getInt();
        int type = buffer.getInt();

        byte[] payload = new byte[length - 10];
        buffer.get(payload);

        if (buffer.getShort() != 0)
            throw new IOException("Invalid packet terminator");

        return new Packet(id, type,
                new String(payload, StandardCharsets.UTF_8));
    }

    public synchronized boolean authenticate(String password)
            throws IOException {
        int id = sendPacket(3, password);
        Packet response = readPacket();

        return response.id() == id && response.type() == 2;
    }

    public synchronized String execute(String command)
            throws IOException {
        int id = sendPacket(2, command);
        Packet response = readPacket();

        if (response.id() == -1)
            throw new IOException("Not authenticated");

        if (response.id() != id || response.type() != 0)
            throw new IOException("Unexpected RCON response");

        return response.payload();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    public record Packet(int id, int type, String payload) {
    }
}