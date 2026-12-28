import gql from 'graphql-tag';
import {addNode, createUser, deleteUser, grantRoles} from '@jahia/cypress';

const TEST_ROLE = 'configPermissionTestRole';
const CONFIG_PID = 'org.jahia.test.config.permission';
const INITIAL_VALUE = 'initial';

type TestUser = {username: string, password: string};
const user = (username: string): TestUser => ({username, password: `${username}Pwd1!`});

const API_USER = user('configApiUser');
const SERVER_ADMIN = user('configServerAdmin');
const USERS = [API_USER, SERVER_ADMIN];

// Removes a role that a previous interrupted run may have left, and accepts that it is absent
const removeRole = () => cy.apolloClient().apollo({
    mutation: gql`mutation { jcr { deleteNode(pathOrId: "/roles/${TEST_ROLE}") } }`,
    errorPolicy: 'all'
});

const writeValue = (value: string) => cy.apollo({
    mutation: gql`
        mutation {
            admin {
                jahia {
                    configuration(pid: "${CONFIG_PID}") {
                        value(name: "value", value: "${value}")
                    }
                }
            }
        }
    `,
    errorPolicy: 'all'
});

// Reads the stored value as root, whatever user the test runs as
const expectStoredValue = (value: string) => {
    cy.apolloClient().apollo({
        query: gql`query { admin { jahia { configuration(pid: "${CONFIG_PID}") { value(name: "value") } } } }`
    }).then(result => {
        expect(result.data.admin.jahia.configuration.value).to.equal(value);
    });
};

describe('Permission of the configuration mutation', () => {
    before('create a role and the users', () => {
        removeRole();
        USERS.forEach(testUser => deleteUser(testUser.username));

        addNode({
            parentPathOrId: '/roles',
            name: TEST_ROLE,
            primaryNodeType: 'jnt:role',
            properties: [
                {name: 'j:roleGroup', value: 'server-role'},
                {name: 'j:privilegedAccess', value: 'true', type: 'BOOLEAN'},
                {name: 'j:permissionNames', values: ['graphqlAdminMutation']}
            ]
        });
        USERS.forEach(testUser => createUser(testUser.username, testUser.password));
        grantRoles('/', [TEST_ROLE], API_USER.username, 'USER');
        grantRoles('/', ['server-administrator'], SERVER_ADMIN.username, 'USER');
    });

    beforeEach('store a known value as root', () => {
        cy.apolloClient();
        writeValue(INITIAL_VALUE);
        expectStoredValue(INITIAL_VALUE);
    });

    after('remove the users and the role', () => {
        cy.apolloClient();
        USERS.forEach(testUser => deleteUser(testUser.username));
        removeRole();
    });

    it('asks for the admin permission', () => {
        cy.apolloClient(API_USER);
        writeValue('changed').then((result: any) => {
            expect(result.errors, 'errors of the mutation').to.have.length(1);
            expect(result.errors[0].path).to.deep.equal(['admin', 'jahia', 'configuration']);
        });
        expectStoredValue(INITIAL_VALUE);
    });

    it('updates the value for a server administrator', () => {
        cy.apolloClient(SERVER_ADMIN);
        writeValue('changed').then((result: any) => {
            expect(result.errors).to.be.undefined;
        });
        expectStoredValue('changed');
    });
});
