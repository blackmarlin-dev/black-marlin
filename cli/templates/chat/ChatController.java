package {{pkg}};

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Form;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Patch;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.chat.AddMember;
import dev.blackmarlin.chat.Attachment;
import dev.blackmarlin.chat.AttachmentForm;
import dev.blackmarlin.chat.AttachmentUpload;
import dev.blackmarlin.chat.ChangeRole;
import dev.blackmarlin.chat.Chat;
import dev.blackmarlin.chat.ChatMember;
import dev.blackmarlin.chat.ChatMessage;
import dev.blackmarlin.chat.ChatSettings;
import dev.blackmarlin.chat.ChatSync;
import dev.blackmarlin.chat.Conversation;
import dev.blackmarlin.chat.EditMessage;
import dev.blackmarlin.chat.NewAttachment;
import dev.blackmarlin.chat.NewDirect;
import dev.blackmarlin.chat.NewGroup;
import dev.blackmarlin.chat.NewMessage;
import dev.blackmarlin.chat.NewReaction;
import dev.blackmarlin.chat.Receipt;
import dev.blackmarlin.chat.RenameConversation;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Download;
import java.util.List;
import java.util.UUID;

/**
 * Conversations, members, history and sync. Chat checks that the caller is a member of every
 * conversation it reads or changes. Decide here who may talk to whom, such as only accounts of
 * one tenant. Added by `marlin add chat`.
 */
@Authenticated
@Controller("/chat")
public class ChatController {

    private final Chat chat;

    public ChatController(Chat chat) {
        this.chat = chat;
    }

    /** The caller's conversations, latest activity first, with unread counts. */
    @Get("/conversations")
    public List<Conversation> conversations(@CurrentUser Principal caller) {
        return chat.conversations(caller.subject());
    }

    /** The caller's direct conversation with another account, created the first time. */
    @Post("/conversations/direct")
    public Conversation direct(@CurrentUser Principal caller, @Body NewDirect direct) {
        return chat.direct(caller.subject(), direct.with());
    }

    /** A group with the caller as its owner. */
    @Post("/conversations")
    @Status(201)
    public Conversation group(@CurrentUser Principal caller, @Body NewGroup group) {
        return chat.group(caller.subject(), group);
    }

    @Get("/conversations/{id}")
    public Conversation conversation(@CurrentUser Principal caller, @Param UUID id) {
        return chat.conversation(caller.subject(), id);
    }

    /** Renames a group: its owner and admins. */
    @Patch("/conversations/{id}")
    public Conversation rename(@CurrentUser Principal caller, @Param UUID id, @Body RenameConversation rename) {
        return chat.rename(caller.subject(), id, rename);
    }

    @Get("/conversations/{id}/members")
    public List<ChatMember> members(@CurrentUser Principal caller, @Param UUID id) {
        return chat.members(caller.subject(), id);
    }

    /** Adds a member to a group: its owner and admins; only the owner adds an admin. */
    @Post("/conversations/{id}/members")
    @Status(201)
    public ChatMember addMember(@CurrentUser Principal caller, @Param UUID id, @Body AddMember member) {
        return chat.addMember(caller.subject(), id, member);
    }

    /** A member's new role: the owner only. OWNER hands the group over. */
    @Patch("/conversations/{id}/members/{account}")
    public ChatMember changeRole(@CurrentUser Principal caller, @Param UUID id, @Param String account,
                                 @Body ChangeRole role) {
        return chat.changeRole(caller.subject(), id, account, role);
    }

    /** Removes a member from a group, or leaves it when the account is the caller's own. */
    @Delete("/conversations/{id}/members/{account}")
    @Status(204)
    public void removeMember(@CurrentUser Principal caller, @Param UUID id, @Param String account) {
        chat.removeMember(caller.subject(), id, account);
    }

    /** Messages before seq ?before= (the latest without it), oldest first: 50, or ?limit= up to 100. */
    @Get("/conversations/{id}/messages")
    public List<ChatMessage> history(@CurrentUser Principal caller, @Param UUID id, @Query Long before,
                                     @Query Integer limit) {
        return chat.history(caller.subject(), id, before, limit);
    }

    /** Sends a message without the socket. A retry with the same clientId returns the stored one. */
    @Post("/conversations/{id}/messages")
    @Status(201)
    public ChatMessage send(@CurrentUser Principal caller, @Param UUID id, @Body NewMessage message) {
        return chat.send(caller.subject(), id, message);
    }

    /** New text for a message the caller sent, within marlin.chat.edit-window. */
    @Patch("/conversations/{id}/messages/{messageId}")
    public ChatMessage edit(@CurrentUser Principal caller, @Param UUID id, @Param UUID messageId,
                            @Body EditMessage edit) {
        return chat.edit(caller.subject(), id, messageId, edit);
    }

    /** Deletes a message for everyone: its sender within the edit window, or a group's owner and admins. */
    @Delete("/conversations/{id}/messages/{messageId}")
    @Status(204)
    public void delete(@CurrentUser Principal caller, @Param UUID id, @Param UUID messageId) {
        chat.delete(caller.subject(), id, messageId);
    }

    /** Deletes a message for the caller only. */
    @Post("/conversations/{id}/messages/{messageId}/hide")
    @Status(204)
    public void hide(@CurrentUser Principal caller, @Param UUID id, @Param UUID messageId) {
        chat.hide(caller.subject(), id, messageId);
    }

    @Post("/conversations/{id}/messages/{messageId}/reactions")
    @Status(204)
    public void react(@CurrentUser Principal caller, @Param UUID id, @Param UUID messageId,
                      @Body NewReaction reaction) {
        chat.react(caller.subject(), id, messageId, reaction);
    }

    @Delete("/conversations/{id}/messages/{messageId}/reactions/{emoji}")
    @Status(204)
    public void unreact(@CurrentUser Principal caller, @Param UUID id, @Param UUID messageId,
                        @Param String emoji) {
        chat.unreact(caller.subject(), id, messageId, emoji);
    }

    /** Uploads a file through the app, to send in a message by its id. */
    @Post("/conversations/{id}/attachments")
    @Status(201)
    public Attachment upload(@CurrentUser Principal caller, @Param UUID id, @Form AttachmentForm form) {
        return chat.upload(caller.subject(), id, form.file());
    }

    /** A signed link to upload a file straight to storage, to send in a message by its id. */
    @Post("/conversations/{id}/attachments/links")
    @Status(201)
    public AttachmentUpload uploadLink(@CurrentUser Principal caller, @Param UUID id,
                                       @Body NewAttachment file) {
        return chat.uploadLink(caller.subject(), id, file);
    }

    /** A file sent in the conversation; images show in the browser, other files download. */
    @Get("/conversations/{id}/attachments/{attachmentId}")
    public Download download(@CurrentUser Principal caller, @Param UUID id, @Param UUID attachmentId) {
        return chat.download(caller.subject(), id, attachmentId);
    }

    /** Who of the other members has the message, and who has read it. */
    @Get("/conversations/{id}/messages/{messageId}/receipts")
    public List<Receipt> receipts(@CurrentUser Principal caller, @Param UUID id, @Param UUID messageId) {
        return chat.receipts(caller.subject(), id, messageId);
    }

    /** What changed since ?since=, across the caller's conversations; every conversation without it. */
    @Get("/sync")
    public ChatSync sync(@CurrentUser Principal caller, @Query String since) {
        return chat.sync(caller.subject(), since);
    }

    @Get("/settings")
    public ChatSettings settings(@CurrentUser Principal caller) {
        return chat.settings(caller.subject());
    }

    @Put("/settings")
    public ChatSettings saveSettings(@CurrentUser Principal caller, @Body ChatSettings settings) {
        return chat.settings(caller.subject(), settings);
    }
}
