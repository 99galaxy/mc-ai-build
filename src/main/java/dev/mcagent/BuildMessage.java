package dev.mcagent;

import io.netty.buffer.ByteBuf;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.UUID;

record BuildMessage(String action, UUID id, String data) implements CustomPacketPayload {
    static final int MAX_LENGTH = 18000;
    static final int GENERATION_SECONDS = 600;
    static final String WORKER_OVERLAP = "[worker_overlap] ";
    static final Type<BuildMessage> TYPE = new Type<>(Identifier.parse("mcagent:build"));
    static final StreamCodec<ByteBuf, BuildMessage> CODEC = StreamCodec.composite(
            ByteBufCodecs.stringUtf8(16), BuildMessage::action,
            UUIDUtil.STREAM_CODEC, BuildMessage::id,
            ByteBufCodecs.stringUtf8(MAX_LENGTH), BuildMessage::data,
            BuildMessage::new);

    @Override public Type<BuildMessage> type() { return TYPE; }
}
