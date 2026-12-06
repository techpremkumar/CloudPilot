package dev.cloudpilot.identity;

import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

@Service
class DbUserDetailsService implements UserDetailsService {

    private final UserRepository users;

    DbUserDetailsService(UserRepository users) {
        this.users = users;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        UserAccount u = users.findByEmail(username).orElseThrow(() -> new UsernameNotFoundException("not found"));
        return User.withUsername(u.email())
                .password(u.passwordHash())
                .disabled(!u.enabled())
                .roles(u.roles().toArray(String[]::new)) // adds the ROLE_ prefix
                .build();
    }
}
