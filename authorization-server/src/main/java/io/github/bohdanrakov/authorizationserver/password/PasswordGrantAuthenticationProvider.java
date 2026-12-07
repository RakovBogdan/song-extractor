package io.github.bohdanrakov.authorizationserver.password;

import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.token.DefaultOAuth2TokenContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;

import java.security.Principal;
import java.util.Set;

public class PasswordGrantAuthenticationProvider implements AuthenticationProvider {

    private final DaoAuthenticationProvider userAuthenticationProvider;
    private final OAuth2AuthorizationService authorizationService;
    private final OAuth2TokenGenerator<? extends OAuth2Token> tokenGenerator;

    public PasswordGrantAuthenticationProvider(UserDetailsService userDetailsService,
                                               OAuth2AuthorizationService authorizationService,
                                               OAuth2TokenGenerator<? extends OAuth2Token> tokenGenerator) {
        this.userAuthenticationProvider = new DaoAuthenticationProvider(userDetailsService);
        this.authorizationService = authorizationService;
        this.tokenGenerator = tokenGenerator;
    }

    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        PasswordGrantAuthenticationToken request = (PasswordGrantAuthenticationToken) authentication;

        OAuth2ClientAuthenticationToken clientPrincipal = authenticateClient(request);
        RegisteredClient client = clientPrincipal.getRegisteredClient();
        Authentication user = authenticateUser(request);
        Set<String> scopes = resolveScopes(request, client);

        DefaultOAuth2TokenContext.Builder tokenContext = tokenContext(request, client, user, scopes);
        OAuth2AccessToken accessToken = generateAccessToken(tokenContext, scopes);
        OAuth2RefreshToken refreshToken = generateRefreshToken(tokenContext, client);

        saveAuthorization(client, user, scopes, accessToken, refreshToken);
        return new OAuth2AccessTokenAuthenticationToken(client, clientPrincipal, accessToken, refreshToken);
    }

    private OAuth2ClientAuthenticationToken authenticateClient(PasswordGrantAuthenticationToken request) {
        if (!(request.getPrincipal() instanceof OAuth2ClientAuthenticationToken clientPrincipal)
                || !clientPrincipal.isAuthenticated()) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
        }
        if (!clientPrincipal.getRegisteredClient().getAuthorizationGrantTypes()
                .contains(PasswordGrantAuthenticationToken.PASSWORD)) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT);
        }
        return clientPrincipal;
    }

    private Authentication authenticateUser(PasswordGrantAuthenticationToken request) {
        try {
            return userAuthenticationProvider.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(request.getUsername(), request.getPassword()));
        } catch (AuthenticationException ex) {
            throw new OAuth2AuthenticationException(
                    new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT, "Bad user credentials", null));
        }
    }

    private Set<String> resolveScopes(PasswordGrantAuthenticationToken request, RegisteredClient client) {
        Set<String> scopes = request.getScopes().isEmpty() ? client.getScopes() : request.getScopes();
        if (!client.getScopes().containsAll(scopes)) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_SCOPE);
        }
        return scopes;
    }

    private DefaultOAuth2TokenContext.Builder tokenContext(PasswordGrantAuthenticationToken request,
                                                           RegisteredClient client,
                                                           Authentication user,
                                                           Set<String> scopes) {
        return DefaultOAuth2TokenContext.builder()
                .registeredClient(client)
                .principal(user)
                .authorizationServerContext(AuthorizationServerContextHolder.getContext())
                .authorizedScopes(scopes)
                .authorizationGrantType(PasswordGrantAuthenticationToken.PASSWORD)
                .authorizationGrant(request);
    }

    private OAuth2AccessToken generateAccessToken(DefaultOAuth2TokenContext.Builder tokenContext, Set<String> scopes) {
        OAuth2Token jwt = generate(tokenContext.tokenType(OAuth2TokenType.ACCESS_TOKEN).build());
        return new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                jwt.getTokenValue(), jwt.getIssuedAt(), jwt.getExpiresAt(), scopes);
    }

    private OAuth2RefreshToken generateRefreshToken(DefaultOAuth2TokenContext.Builder tokenContext,
                                                    RegisteredClient client) {
        if (!client.getAuthorizationGrantTypes().contains(AuthorizationGrantType.REFRESH_TOKEN)) {
            return null;
        }
        return (OAuth2RefreshToken) generate(tokenContext.tokenType(OAuth2TokenType.REFRESH_TOKEN).build());
    }

    private void saveAuthorization(RegisteredClient client, Authentication user, Set<String> scopes,
                                   OAuth2AccessToken accessToken, OAuth2RefreshToken refreshToken) {
        OAuth2Authorization.Builder authorization = OAuth2Authorization.withRegisteredClient(client)
                .principalName(user.getName())
                .authorizationGrantType(PasswordGrantAuthenticationToken.PASSWORD)
                .authorizedScopes(scopes)
                .attribute(Principal.class.getName(), user)
                .accessToken(accessToken);
        if (refreshToken != null) {
            authorization.refreshToken(refreshToken);
        }
        authorizationService.save(authorization.build());
    }

    private OAuth2Token generate(OAuth2TokenContext context) {
        OAuth2Token token = tokenGenerator.generate(context);
        if (token == null) {
            throw new OAuth2AuthenticationException(new OAuth2Error(OAuth2ErrorCodes.SERVER_ERROR,
                    "Could not generate the " + context.getTokenType().getValue(), null));
        }
        return token;
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return PasswordGrantAuthenticationToken.class.isAssignableFrom(authentication);
    }
}
