import org.jahia.services.content.JCRCallback
import org.jahia.services.content.JCRSessionWrapper
import org.jahia.services.content.JCRTemplate

import javax.jcr.RepositoryException

// Grants a role to a user on a node with a system session, as an installation upgraded from an older Jahia may hold it.
//
// Tokens NODE_PATH, USERNAME and ROLE are substituted by cy.executeGroovy.
JCRTemplate.getInstance().doExecuteWithSystemSession(new JCRCallback<Object>() {
    Object doInJCR(JCRSessionWrapper session) throws RepositoryException {
        session.getNode("NODE_PATH").grantRoles("u:USERNAME", ["ROLE"] as Set)
        session.save()
        return null
    }
})
