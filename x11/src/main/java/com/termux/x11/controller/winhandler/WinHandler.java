package com.termux.x11.controller.winhandler;

import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;


import com.termux.x11.MainActivity;
import com.termux.x11.controller.core.StringUtils;
import com.termux.x11.controller.inputcontrols.ControlsProfile;
import com.termux.x11.controller.inputcontrols.ExternalController;
import com.termux.x11.controller.inputcontrols.GamepadState;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

public class WinHandler {
    private static final short SERVER_PORT = 7947;
    private static final short CLIENT_PORT = 7946;
    public static final byte FLAG_INPUT_TYPE_XINPUT = 0x04;
    public static final byte FLAG_INPUT_TYPE_DINPUT = 0x08;
    public static final byte DEFAULT_INPUT_TYPE = FLAG_INPUT_TYPE_XINPUT;
    private DatagramSocket socket;
    private final ByteBuffer sendData = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer receiveData = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
    private final DatagramPacket sendPacket = new DatagramPacket(sendData.array(), 64);
    private final DatagramPacket receivePacket = new DatagramPacket(receiveData.array(), 64);
    private final ArrayDeque<Runnable> actions = new ArrayDeque<>();
    private boolean initReceived = false;
    private boolean running = false;
    private ExternalController currentController;
    private final ArrayDeque<byte[]> gamepadStateQueue = new ArrayDeque<>();
    private InetAddress localhost;
    private byte inputType = DEFAULT_INPUT_TYPE;
    private final MainActivity activity;
    private final List<Integer> gamepadClients = new CopyOnWriteArrayList<>();

    public WinHandler(MainActivity activity) {
        this.activity = activity;
    }

    private boolean sendPacket(int port) {
        try {
            int size = sendData.position();
            if (size == 0) return false;
            sendPacket.setAddress(localhost);
            sendPacket.setPort(port);
            socket.send(sendPacket);
            return true;
        }
        catch (IOException e) {
            return false;
        }
    }

    public void exec(String command) {
        command = command.trim();
        if (command.isEmpty()) return;
        String[] cmdList = command.split(" ", 2);
        final String filename = cmdList[0];
        final String parameters = cmdList.length > 1 ? cmdList[1] : "";

        addAction(() -> {
            byte[] filenameBytes = filename.getBytes();
            byte[] parametersBytes = parameters.getBytes();

            sendData.rewind();
            sendData.put(RequestCodes.EXEC);
            sendData.putInt(filenameBytes.length + parametersBytes.length + 8);
            sendData.putInt(filenameBytes.length);
            sendData.putInt(parametersBytes.length);
            sendData.put(filenameBytes);
            sendData.put(parametersBytes);
            sendPacket(CLIENT_PORT);
        });
    }

// In WinHandler.java
public boolean isControllerRegistered(int deviceId) {
    return currentController != null && currentController.getDeviceId() == deviceId;

}

    public void mouseEvent(int flags, int dx, int dy, int wheelDelta) {
        if (!initReceived) return;
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.MOUSE_EVENT);
            sendData.putInt(10);
            sendData.putInt(flags);
            sendData.putShort((short)dx);
            sendData.putShort((short)dy);
            sendData.putShort((short)wheelDelta);
            sendData.put((byte)((flags & MouseEventFlags.MOVE) != 0 ? 1 : 0)); // cursor pos feedback
            sendPacket(CLIENT_PORT);
        });
    }

    public void keyboardEvent(byte vkey, int flags) {
        if (!initReceived) return;
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.KEYBOARD_EVENT);
            sendData.put(vkey);
            sendData.putInt(flags);
            sendPacket(CLIENT_PORT);
        });
    }

    private void addAction(Runnable action) {
        synchronized (actions) {
            actions.add(action);
            actions.notify();
        }
    }

    private void startSendThread() {
        Executors.newSingleThreadExecutor().execute(() -> {
            while (running) {
                synchronized (actions) {
                    while (initReceived && !actions.isEmpty()) actions.poll().run();
                    try {
                        actions.wait();
                    }
                    catch (InterruptedException e) {}
                }
            }
        });
    }

    public void stop() {
        running = false;

        if (socket != null) {
            socket.close();
            socket = null;
        }

        synchronized (actions) {
            actions.notify();
        }
    }

    private void sendDatagram(ByteBuffer buffer, int port) {
        try {
            int size = buffer.position();
            if (size == 0 || socket == null || socket.isClosed() || localhost == null) return;
            DatagramPacket packet = new DatagramPacket(buffer.array(), size, localhost, port);
            socket.send(packet);
        } catch (IOException e) {
            Log.w("WinHandler", "Failed to send packet to port " + port, e);
        }
    }

    private void handleRequest(byte requestCode, final int port) {
        switch (requestCode) {
            case RequestCodes.INIT: {
                initReceived = true;

                synchronized (actions) {
                    actions.notify();
                }
                break;
            }
            case RequestCodes.GET_GAMEPAD: {
                boolean isXInput = receiveData.get() == 1;
                boolean notify = receiveData.get() == 1;
                final ControlsProfile profile = activity.getInputControlsView() != null
                        ? activity.getInputControlsView().getProfile() : null;
                final boolean useVirtualGamepad = profile != null && profile.isVirtualGamepad();

                if (!useVirtualGamepad && (currentController == null || !currentController.isConnected())) {
                    currentController = ExternalController.getController(0);
                }

                final ExternalController targetController = currentController;
                final boolean enabled = (!useVirtualGamepad && targetController != null) || useVirtualGamepad;
                final byte currentInputType = this.inputType;

                if (enabled && notify) {
                    if (!gamepadClients.contains(port)) gamepadClients.add(port);
                } else {
                    gamepadClients.remove(Integer.valueOf(port));
                }

                addAction(() -> {
                    ByteBuffer buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
                    buf.put(RequestCodes.GET_GAMEPAD);

                    if (enabled) {
                        int id = useVirtualGamepad ? profile.id : targetController.getDeviceId();
                        String name = useVirtualGamepad ? profile.getName() : targetController.getName();
                        byte[] bytes = (name != null ? name : "").getBytes();
                        buf.putInt(id);
                        buf.put(currentInputType);
                        buf.putInt(bytes.length);
                        buf.put(bytes);
                    } else {
                        buf.putInt(0);
                    }

                    sendDatagram(buf, port);
                });
                break;
            }
            case RequestCodes.GET_GAMEPAD_STATE: {
                final int gamepadId = receiveData.getInt();
                final ControlsProfile profile = activity.getInputControlsView() != null
                        ? activity.getInputControlsView().getProfile() : null;
                final boolean useVirtualGamepad = profile != null && profile.isVirtualGamepad();

                if (!useVirtualGamepad && currentController != null && currentController.getDeviceId() != gamepadId) {
                    currentController = null;
                }

                final ExternalController targetController = currentController;
                final boolean enabled = (!useVirtualGamepad && targetController != null) || useVirtualGamepad;
                final byte currentInputType = this.inputType;

                addAction(() -> {
                    ByteBuffer buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
                    buf.put(RequestCodes.GET_GAMEPAD_STATE);
                    buf.put((byte) (enabled ? 1 : 0));

                    if (enabled) {
                        GamepadState state = useVirtualGamepad ? profile.getGamepadState() : targetController.state;
                        int id = useVirtualGamepad ? profile.id : targetController.getDeviceId();
                        buf.putInt(id);
                        buf.put(state.toByteArray(currentInputType));
                    }

                    sendDatagram(buf, port);
                });
                break;
            }
            case RequestCodes.RELEASE_GAMEPAD: {
                currentController = null;
                gamepadClients.clear();
                break;
            }
            case RequestCodes.CURSOR_POS_FEEDBACK: {
                short x = receiveData.getShort();
                short y = receiveData.getShort();
//                XServer xServer = activity.getXServer();
//                xServer.pointer.setX(x);
//                xServer.pointer.setY(y);
//                activity.getXServerView().requestRender();
                break;
            }
        }
    }

    public void start() {
        try {
            localhost = InetAddress.getLocalHost();
        }
        catch (UnknownHostException e) {
            try {
                localhost = InetAddress.getByName("127.0.0.1");
            }
            catch (UnknownHostException ex) {}
        }

        running = true;
        startSendThread();
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                socket = new DatagramSocket(null);
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress((InetAddress)null, SERVER_PORT));

                while (running) {
                    socket.receive(receivePacket);
                    synchronized (actions) {
                        receiveData.rewind();
                        byte requestCode = receiveData.get();
                        handleRequest(requestCode, receivePacket.getPort());
                    }
                }
            }
            catch (IOException e) {}
        });
    }

    public void sendGamepadState() {
        Log.d("sendGamepadState", "port:" + initReceived);
        if (!initReceived || gamepadClients.isEmpty()) return;
        final ControlsProfile profile = activity.getInputControlsView() != null
                ? activity.getInputControlsView().getProfile() : null;
        final boolean useVirtualGamepad = profile != null && profile.isVirtualGamepad();
        final ExternalController targetController = currentController;
        final boolean enabled = (!useVirtualGamepad && targetController != null) || useVirtualGamepad;
        final byte currentInputType = this.inputType;

        for (final int port : gamepadClients) {
            addAction(() -> {
                ByteBuffer buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
                buf.put(RequestCodes.GET_GAMEPAD_STATE);
                buf.put((byte) (enabled ? 1 : 0));

                if (enabled) {
                    int id = useVirtualGamepad ? profile.id : targetController.getDeviceId();
                    GamepadState state = useVirtualGamepad ? profile.getGamepadState() : targetController.state;
                    buf.putInt(id);
                    buf.put(state.toByteArray(currentInputType));
                }

                sendDatagram(buf, port);
            });
        }
    }

    public boolean onGenericMotionEvent(MotionEvent event) {
        boolean handled = false;
        if (currentController != null && currentController.getDeviceId() == event.getDeviceId()) {
            handled = currentController.updateStateFromMotionEvent(event);
            if (handled) sendGamepadState();
            return false;
        }
        return false;
    }
    public void saveGamepadState(GamepadState state) {
        synchronized (gamepadStateQueue) {
            if (gamepadStateQueue.size() > 20) gamepadStateQueue.removeLast();
            gamepadStateQueue.add(state.toByteArray());
        }
    }
    public boolean onKeyEvent(KeyEvent event) {
        boolean handled = false;
        if (currentController != null && currentController.getDeviceId() == event.getDeviceId() && event.getRepeatCount() == 0) {
            int action = event.getAction();

            if (action == KeyEvent.ACTION_DOWN) {
                handled = currentController.updateStateFromKeyEvent(event);
            }
            else if (action == KeyEvent.ACTION_UP) {
                handled = currentController.updateStateFromKeyEvent(event);
            }

if (handled) sendGamepadState();
return false; //  don’t consume the event, let X11 use it too
        }
        return false;
    }

    public byte getInputType() {
        return inputType;
    }

    public void setInputType(byte inputType) {
        this.inputType = inputType;
    }

    public ExternalController getCurrentController() {
        return currentController;
    }
}
