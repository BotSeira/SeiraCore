package xyz.zcraft.seira.data;

import com.google.gson.annotations.SerializedName;

public record MessageMention(
        boolean bot,
        String id,
        @SerializedName("is_you") boolean isYou,
        @SerializedName("member_nickname") String memberNickname,
        @SerializedName("member_openid") String memberOpenid,
        @SerializedName("member_role") String memberRole,
        String scope,
        String username
) {
}
