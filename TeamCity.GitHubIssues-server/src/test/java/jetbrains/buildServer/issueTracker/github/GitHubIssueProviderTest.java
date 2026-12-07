

package jetbrains.buildServer.issueTracker.github;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.serverSide.SProject;
import jetbrains.buildServer.serverSide.oauth.OAuthConnectionDescriptor;
import jetbrains.buildServer.serverSide.oauth.OAuthConnectionsManager;
import jetbrains.buildServer.serverSide.oauth.OAuthToken;
import jetbrains.buildServer.serverSide.oauth.OAuthTokensStorage;
import jetbrains.buildServer.serverSide.oauth.github.GHEOAuthProvider;
import jetbrains.buildServer.serverSide.oauth.hostValidation.HostValidationResult;
import jetbrains.buildServer.serverSide.oauth.hostValidation.HostValidatorBase;
import jetbrains.buildServer.users.SUser;
import jetbrains.buildServer.users.UserModel;
import jetbrains.buildServer.util.TestFor;
import jetbrains.buildServer.web.openapi.PluginDescriptor;
import org.jetbrains.annotations.NotNull;
import org.jmock.Expectations;
import org.jmock.Mockery;
import org.jmock.lib.concurrent.Synchroniser;
import org.jmock.lib.legacy.ClassImposteriser;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * Created with IntelliJ IDEA.
 *
 * @author Oleg Rybak (oleg.rybak@jetbrains.com)
 */
public class GitHubIssueProviderTest extends BaseTestCase {

  private static final String CONNECTION_ID = "PROJECT_EXT_2";
  private static final String TOKEN_REFERENCE = "oauth:1:" + CONNECTION_ID + ":victim";

  private Mockery m;

  private OAuthTokensStorage myStorage;
  private UserModel myUserModel;
  private OAuthConnectionsManager myConnectionsManager;
  private SProject myProject;

  private PluginDescriptor myDescriptor;
  private GitHubIssueProviderType myType;
  private GitHubIssueProvider myProvider;

  private final Synchroniser synchroniser = new Synchroniser();

  @Override
  @BeforeMethod
  public void setUp() throws Exception {
    super.setUp();
    m = new Mockery() {{
      setImposteriser(ClassImposteriser.INSTANCE);
      setThreadingPolicy(synchroniser);
    }};
    myDescriptor = m.mock(PluginDescriptor.class);
    m.checking(new Expectations() {{
      allowing(myDescriptor).getPluginResourcesPath(with(any(String.class)));
      will(returnValue("path"));
    }});
    myType = new GitHubIssueProviderType(myDescriptor);
    final GitHubIssueFetcher fetcher = m.mock(GitHubIssueFetcher.class);
    m.checking(new Expectations() {{
      allowing(fetcher);
    }});
    myStorage = m.mock(OAuthTokensStorage.class);
    myUserModel = m.mock(UserModel.class);
    myConnectionsManager = m.mock(OAuthConnectionsManager.class);
    myProject = m.mock(SProject.class);
    m.checking(new Expectations() {{
      allowing(myProject).getExternalId();
      will(returnValue("Project"));
    }});
    final GitHubIssueProviderFactory factory = new GitHubIssueProviderFactory(myType, fetcher, myStorage, myUserModel, myConnectionsManager);
    myProvider = (GitHubIssueProvider) factory.createProvider(myProject);
  }

  @Test
  public void testSetProperties_3rdPartyProvider() throws Exception {
    myProvider.setProperties(getProperties("repo/owner"));
    assertEquals("https://github.com/repo/owner", myProvider.getProperties().get("host"));
  }

  @Test
  public void testSetProperties_NewProvider() throws Exception {
    myProvider.setProperties(getProperties("https://github.com/repo/owner"));
    assertEquals("https://github.com/repo/owner", myProvider.getProperties().get("host"));
  }

  @Test
  public void testValidate_3rdPartyProvider_Valid() throws Exception {
    assertEmpty(myProvider.getPropertiesProcessor().process(getProperties("repo/owner")));
  }

  @Test
  @TestFor(issues = "TW-45803")
  public void testValidate_3rdPartyProvider_NoAuthType() throws Exception {
    final Map<String, String> properties = getProperties("repo/owner");
    properties.remove(GitHubConstants.PARAM_AUTH_TYPE);
    assertEmpty(myProvider.getPropertiesProcessor().process(properties));
  }

  @Test
  public void testValidate_NewProvider_Valid() throws Exception {
    assertEmpty(myProvider.getPropertiesProcessor().process(getProperties("https://github.com/repo/owner")));
  }

  @Test(timeOut = 10000)
  public void test_ReDoS_parsing_number() throws Exception {
    ExecutorService regexExecutor = Executors.newSingleThreadExecutor();
    Future<String> issueId = regexExecutor.submit(new Callable<String>() {
      @Override
      public String call() throws Exception {
        Map<String, String> properties = getProperties("https://github.com/repo/owner");
        properties.put("pattern", "(?<![a-zA-Z-])(((((a+)+)+)+)-\\d+)");
        myProvider.setProperties(properties);
        return myProvider.extractId("issue #aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaab");
      }
    });

    try {
      issueId.get(3, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      //calculating was iterrupted by MatcherUtil due to ReDos vulnerability
      assertTrue(e.getMessage().contains("regular expression is considered too time-consuming"));
    } catch (TimeoutException te) {
      //calculating should be interrupted by extractId method
      fail("issue id calculating was not interrupted by extractId method");
    }
  }

  @Test
  @TestFor(issues = "TW-104521")
  public void testOAuthToken_UsedForHostOfConnection() throws Exception {
    final SUser tokenOwner = m.mock(SUser.class);
    final OAuthConnectionDescriptor connection = mockEnterpriseConnection("ghe.example.com");
    m.checking(new Expectations() {{
      oneOf(myConnectionsManager).findConnectionById(myProject, CONNECTION_ID);
      will(returnValue(connection));
      oneOf(myUserModel).findUserById(1L);
      will(returnValue(tokenOwner));
      oneOf(myStorage).getUserTokens(CONNECTION_ID, tokenOwner, myProject, false);
      will(returnValue(Collections.singleton(new OAuthToken("token_value", "scope", "victim", 123, 1))));
    }});

    myProvider.setProperties(getOAuthProperties("https://ghe.example.com/owner/repo"));

    assertEquals("token_value", myProvider.getProperties().get(GitHubConstants.PARAM_ACCESS_TOKEN));
  }

  @Test
  @TestFor(issues = "TW-104521")
  public void testOAuthToken_NotUsedForForeignHost() throws Exception {
    final SUser tokenOwner = m.mock(SUser.class);
    final OAuthConnectionDescriptor connection = mockEnterpriseConnection("ghe.example.com");
    m.checking(new Expectations() {{
      oneOf(myConnectionsManager).findConnectionById(myProject, CONNECTION_ID);
      will(returnValue(connection));
      allowing(myUserModel).findUserById(1L);
      will(returnValue(tokenOwner));
      never(myStorage);
    }});

    myProvider.setProperties(getOAuthProperties("http://attacker.example.org/owner/repo"));

    assertEquals(TOKEN_REFERENCE, myProvider.getProperties().get(GitHubConstants.PARAM_ACCESS_TOKEN));
  }

  private OAuthConnectionDescriptor mockEnterpriseConnection(@NotNull final String connectionHost) {
    final OAuthConnectionDescriptor connection = m.mock(OAuthConnectionDescriptor.class);
    m.checking(new Expectations() {{
      allowing(connection).getId();
      will(returnValue(CONNECTION_ID));
      allowing(connection).getProviderType();
      will(returnValue(GHEOAuthProvider.TYPE));
      allowing(connection).getHostValidator();
      will(returnValue(new HostValidatorBase() {
        @NotNull
        @Override
        protected HostValidationResult doValidateHost(@NotNull String host) {
          return compareHosts(connectionHost, host);
        }
      }));
    }});
    return connection;
  }

  private Map<String, String> getOAuthProperties(@NotNull final String repo) {
    final Map<String, String> result = getProperties(repo);
    result.put(GitHubConstants.PARAM_AUTH_TYPE, GitHubConstants.AUTH_ACCESSTOKEN);
    result.put(GitHubConstants.PARAM_ACCESS_TOKEN, TOKEN_REFERENCE);
    return result;
  }

  private Map<String, String> getProperties(@NotNull final String repo) {
    final Map<String, String> result = new HashMap<>(myType.getDefaultProperties());
    result.put(GitHubConstants.PARAM_REPOSITORY, repo);
    return result;
  }

  @Override
  @AfterMethod
  public void tearDown() throws Exception {
    super.tearDown();
    m.assertIsSatisfied();
  }
}