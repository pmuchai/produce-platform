package com.primeroot.platform.chat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/chat")
public class AdminChatController {
	private static final String STATE = AdminChatController.class.getName();
	private final AdminChatAccess access;
	private final ObjectProvider<AdminChatService> chat;

	public AdminChatController(AdminChatAccess access, ObjectProvider<AdminChatService> chat) {
		this.access = access;
		this.chat = chat;
	}

	@PostMapping
	public AdminChatService.Reply answer(@Valid @RequestBody Question question, HttpSession session) {
		access.requireAdmin();
		var service = chat.getIfAvailable();
		if (service == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Admin chat is not enabled.");
		var state = state(session);
		synchronized (state) {
			if (state.busy) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "A chat request is already in progress.");
			var now = Instant.now();
			if (now.isAfter(state.window.plusSeconds(600))) { state.window = now; state.requests = 0; }
			if (++state.requests > 20) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Chat limit reached. Try again in ten minutes.");
			state.busy = true;
		}
		try {
			var result = service.answer(question.message().strip(), List.copyOf(state.history));
			state.history.add(new UserMessage(question.message().strip()));
			state.history.add(new AssistantMessage(result.answer()));
			while (state.history.size() > 6) state.history.subList(0, 2).clear();
			while (state.history.stream().mapToInt(message -> message.getText().length()).sum() > 6000) {
				state.history.subList(0, 2).clear();
			}
			return result;
		} finally {
			synchronized (state) { state.busy = false; }
		}
	}

	@DeleteMapping
	public java.util.Map<String, String> clear(HttpSession session) {
		access.requireAdmin();
		var state = state(session);
		synchronized (state) {
			if (state.busy) throw new ResponseStatusException(HttpStatus.CONFLICT, "Wait for the current answer before clearing chat.");
			state.history.clear();
		}
		return java.util.Map.of("status", "cleared");
	}

	private State state(HttpSession session) {
		synchronized (session) {
			var state = (State) session.getAttribute(STATE);
			if (state == null) { state = new State(); session.setAttribute(STATE, state); }
			return state;
		}
	}

	public record Question(@NotBlank @Size(max = 1000) String message) {}
	private static final class State {
		private final List<Message> history = new ArrayList<>();
		private Instant window = Instant.now();
		private int requests;
		private boolean busy;
	}
}
